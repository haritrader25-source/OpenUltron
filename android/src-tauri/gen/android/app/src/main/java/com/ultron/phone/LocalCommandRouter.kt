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
    private const val KEY_PENDING_CLARIFY = "pending_alarm_clarify"
    private const val KEY_PENDING_REMINDER = "pending_reminder_state"
    private const val KEY_LAST_REMINDER_CTX = "last_reminder_context"
    private const val CLARIFY_TTL_MS = 120_000L
    private const val CONTEXT_TTL_MS = 5L * 60_000L

    const val MODE_REMINDER = ReminderAlarmReceiver.MODE_REMINDER
    const val MODE_WAKEUP = ReminderAlarmReceiver.MODE_WAKEUP

    private val MALAYALAM_SCRIPT = Regex("[\\u0D00-\\u0D7F]")
    private val MANGLISH_HINT = Regex(
        "\\b(ethra|ethraya|ethrayayi|samayam|samayathu|samayath|mani|manikku|aayi|ayi|ippo|ippol|divasam|divasavum|ella|theeyathi|thiyathi|innu|innathe|naale|aazhcha|baakki|bakki|chilavu|chelavu|roopa|ormippikku|ormmippikku|ormipikku|ormippikkanam|ormmippikkanam|ormippikane|ormipikkamo|ormikk|urangikko|orangikko|kazhinju|kazhinj|kazinj|kazhikkan|kudikkan|edukkan|cheyyan|cheyyanam|cheythu|parayu|parayanam|paranjaal|para|undo|und|aano|aanu|ennu|cheyyu|njan|entha|enthu|engane|illa|undu|venam|venda|ravile|uchakku|vaikunneram|vaikittu|rathri|vilikkan|vilikkanam|vilikku|vilichunarthanam|ezhunelppikkanam|ezhunettu|mathi|enne|ozhivakku|veettilekk|voice\\s*lude)\\b",
        RegexOption.IGNORE_CASE
    )

    // Broad reminder/alarm intent/verb detector including Malayalam/Manglish wake-up words and STT mishears.
    private const val REMINDER_VERB_PATTERN =
        "(?:ormm?ippik\\w*|ormm?ipik\\w*|ormm?ikk\\w*|ormeppik\\w*|ormappik\\w*|ormpikk\\w*|ormupikk\\w*|ormakk\\w*|ormippa\\w*|ormichu|ormiche|urangikk\\w*|orangikk\\w*|urampikk\\w*|vilichunarth\\w*|vilich\\s*unarth\\w*|vilich\\w*\\s*kond\\s*irikk\\w*|ezhunelp\\w*|ezhunnelp\\w*|ezhunel\\w*|unart\\w*|enne\\s+vilik\\w*|vilikkan\\w*|vilikkane|vilikku|vilikk\\b|parayanam|parayane|paranjaal\\s*mathi|paranjal\\s*mathi|remind(?:er|s|ed|ing)?(?:\\s*cheyy\\w*)?|reminder\\s*vekk\\w*|reminder\\s*id\\w*|alarms?(?:\\s*set|\\s*vekk\\w*|\\s*id\\w*)?|wake\\s*me(?:\\s*up)?|set\\s*(?:an?\\s*)?alarm|ഓർമ്മിപ്പ\\S*|ഓർമിപ്പ\\S*|ഓർമ്മപ്പെടുത്ത\\S*|ഓർമപ്പെടുത്ത\\S*|ഓർമ്മിക്ക\\S*|ഓർമിക്ക\\S*|ഉറങ്ങിക്ക\\S*|റിമൈൻഡ\\S*|വിളിച്ചുണർ\\S*|വിളിച്ചു\\s*കൊണ്ടിരിക്ക\\S*|വിളിച്ചുകൊണ്ടിരിക്ക\\S*|വിളിച്ചോണ്ടിരിക്ക\\S*|എഴുന്നേൽപ്പി\\S*|ഉണർത്ത\\S*|വിളിക്കണ\\S*|വിളിക്കൂ|വിളിച്ച്|പറയണം|പറഞ്ഞാൽ\\s*മതി|അലാറം|അലാറ\\S*|അലാം|വയ്ക്കുക|വെക്കുക|വെയ്ക്കുക|വയ്ക്കൂ|വെക്കൂ|വയ്ക്കണം|വെക്കണം|സെറ്റ്\\s*ചെയ്യ\\S*)"
    private val REMINDER_VERB_RE = Regex(REMINDER_VERB_PATTERN, RegexOption.IGNORE_CASE)
    private val REMINDER_INTENT_RE = Regex(
        "(?:\\b(?:ormm?ippik\\w*|ormm?ipik\\w*|ormm?ikk\\w*|ormeppik\\w*|ormappik\\w*|ormpikk\\w*|ormupikk\\w*|ormakk\\w*|ormippa\\w*|ormichu|ormiche|urangikk\\w*|orangikk\\w*|urampikk\\w*|vilichunarth\\w*|vilich\\s*unarth\\w*|vilich\\w*\\s*kond\\s*irikk\\w*|reply\\s+tharunn\\w*\\s+vare|ezhunelkk\\w*\\s+vare|uranga(?:a?the|n\\s+pov\\w*)\\s+vilik\\w*|ezhunelp\\w*|ezhunnelp\\w*|unart\\w*|enne\\s+vilik\\w*|vilikkan\\w*|vilikkane|vilikku|parayanam|parayane|remind(?:er)?|set\\s+(?:a\\s+)?reminder|alarm|alarms|wake\\s*me(?:\\s*up)?)\\b|ഓർമ്മിപ്പ|ഓർമിപ്പ|ഓർമ്മപ്പെടുത്ത|ഓർമപ്പെടുത്ത|ഓർമ്മിക്ക|ഓർമിക്ക|ഉറങ്ങിക്ക|റിമൈൻഡ|വിളിച്ചുണർ|വിളിച്ചു\\s*കൊണ്ടിരിക്ക|വിളിച്ചുകൊണ്ടിരിക്ക|വിളിച്ചോണ്ടിരിക്ക|എഴുന്നേൽക്കുന്നത്\\s*വരെ|എഴുന്നേൽക്കുന്നതു\\s*വരെ|ഉറങ്ങാൻ\\s*പോവാതെ|ഉറങ്ങാതെ\\s*വിളിക്ക|എഴുന്നേൽപ്പി|ഉണർത്ത|എന്നെ\\s*വിളി|വിളിക്കൂ|വിളിക്കണ|പറയണം|അലാറം|അലാറ|അലാം)",
        RegexOption.IGNORE_CASE
    )
    private val STRONG_CREATE_VERB_RE = Regex(
        "(?:\\b(?:ormm?ippik\\w*|ormm?ipik\\w*|ormm?ikk\\w*|ormeppik\\w*|ormappik\\w*|ormpikk\\w*|ormupikk\\w*|ormakk\\w*|ormippa\\w*|remind(?:\\s+me)?(?:\\s*cheyy\\w*)?|parayanam|parayane|paranjaal\\s*mathi|paranjal\\s*mathi|vilichunarth\\w*|vilich\\w*\\s*kond\\s*irikk\\w*|reply\\s+tharunn\\w*\\s+vare|ezhunelp\\w*|wake\\s*me(?:\\s*up)?|set\\s*(?:an?\\s*)?(?:alarm|reminder)|alarm\\s*(?:set|vekk\\w*|id\\w*))\\b|ഓർമ്മിപ്പ|ഓർമിപ്പ|ഓർമ്മപ്പെടുത്ത|ഓർമപ്പെടുത്ത|പറയണം|പറഞ്ഞാൽ\\s*മതി|വിളിച്ചുണർ|വിളിച്ചു\\s*കൊണ്ടിരിക്ക|വിളിച്ചുകൊണ്ടിരിക്ക|വിളിച്ചോണ്ടിരിക്ക|എഴുന്നേൽക്കുന്നത്\\s*വരെ|എഴുന്നേൽക്കുന്നതു\\s*വരെ|ഉറങ്ങാൻ\\s*പോവാതെ|ഉറങ്ങാതെ\\s*വിളിക്ക|എഴുന്നേൽപ്പി|അലാറം\\s*(?:വയ്ക്ക|വെക്ക|വെയ്ക്ക|സെറ്റ്|ഇട)|അലാം\\s*(?:വയ്ക്ക|വെക്ക|വെയ്ക്ക|സെറ്റ്|ഇട))",
        RegexOption.IGNORE_CASE
    )

    // Persistent wake-up alarm phrases: NEVER treat as a phone call, ALWAYS MODE_WAKEUP.
    private val PERSISTENT_WAKE_ALARM_RE = Regex(
        "(?:\\b(?:vilich\\w*\\s*kond\\s*irikk\\w*|vilichu\\s*kondirikk\\w*|reply\\s+tharunn\\w*\\s+vare(?:\\s+vilik\\w*)?|njan\\s+ezhunelk\\w*\\s+vare|ezhunelkk\\w*\\s+vare|uranga(?:a?the|n\\s+pov\\w*)\\s+vilik\\w*|paranjukondirikk\\w*|paranjondirikk\\w*)\\b|വിളിച്ചു\\s*കൊണ്ടിരിക്ക\\S*|വിളിച്ചുകൊണ്ടിരിക്ക\\S*|വിളിച്ച്\\s*.*കൊണ്ടിരിക്ക\\S*|വിളിച്ചോണ്ടിരിക്ക\\S*|എഴുന്നേൽക്കുന്നത്\\s*വരെ|എഴുന്നേൽക്കുന്നതു\\s*വരെ|ഉണരുന്നത്\\s*വരെ|ഉണരുന്നതു\\s*വരെ|ഉറങ്ങാൻ\\s*പോവാതെ\\s*വിളിക്ക\\S*|ഉറങ്ങാതെ\\s*വിളിക്ക\\S*|ഉറങ്ങാതിരിക്കാൻ\\s*വിളിക്ക\\S*|റിപ്ലൈ\\s*തരുന്നതു?\\s*വരെ|പറഞ്ഞുകൊണ്ടിരിക്ക\\S*|പറഞ്ഞോണ്ടിരിക്ക\\S*)",
        RegexOption.IGNORE_CASE
    )
    private val PERSISTENT_WAKE_NOISE_RE = Regex(
        "(?:\\b(?:vilich\\w*\\s*kond\\s*irikk\\w*|vilichu\\s*kondirikk\\w*|reply\\s+tharunn\\w*\\s+vare(?:\\s+vilik\\w*)?|reply\\s+thannal\\s+stop|njan\\s+ezhunelk\\w*\\s+vare|ezhunelkk\\w*\\s+vare|uranga(?:a?the|n\\s+pov\\w*)\\s+vilik\\w*|paranjukondirikk\\w*|paranjondirikk\\w*|enne\\s+vilich\\w*|vilich\\w*)\\b|വിളിച്ചു\\s*കൊണ്ടിരിക്ക\\S*|വിളിച്ചുകൊണ്ടിരിക്ക\\S*|വിളിച്ചോണ്ടിരിക്ക\\S*|ഞാൻ\\s*എഴുന്നേൽക്കുന്നത്\\s*വരെ|ഞാൻ\\s*എഴുന്നേൽക്കുന്നതു\\s*വരെ|എഴുന്നേൽക്കുന്നത്\\s*വരെ|എഴുന്നേൽക്കുന്നതു\\s*വരെ|ഉണരുന്നത്\\s*വരെ|ഉണരുന്നതു\\s*വരെ|ഉറങ്ങാൻ\\s*പോവാതെ\\s*വിളിക്ക\\S*|ഉറങ്ങാതെ\\s*വിളിക്ക\\S*|ഉറങ്ങാതിരിക്കാൻ\\s*വിളിക്ക\\S*|റിപ്ലൈ\\s*തരുന്നതു?\\s*വരെ|പറഞ്ഞുകൊണ്ടിരിക്ക\\S*|പറഞ്ഞോണ്ടിരിക്ക\\S*|എന്നെ\\s*വിളിച്ച്|എന്നെ\\s*വിളിക്ക\\S*)",
        RegexOption.IGNORE_CASE
    )
    private val INLINE_CORRECTION_RE = Regex(
        "(?:\\s|^)(?:അല്ല|അല്ലല്ല|അല്ലെങ്കിൽ|മാറ്റി|alla+|not|no|instead)(?:\\s+|$)",
        RegexOption.IGNORE_CASE
    )

    // Recurring daily detector.
    private val DAILY_RE = Regex(
        "\\b(?:daily|every\\s*day|everyday|ella\\s+divas\\w*|elladivas\\w*|divasavum|nithyam)\\b|എല്ലാ\\s*ദിവസവും|ദിവസവും|നിത്യം",
        RegexOption.IGNORE_CASE
    )

    // Context reference phrases resolved from last_reminder_context (5-minute TTL).
    private val SAME_TIME_REF_RE = Regex(
        "(?:\\b(?:aa|athe|athae|same|that)\\s+samayath\\w*|\\b(?:same|that)\\s+time\\b|ആ\\s*സമയത്ത്|ആ\\s*സമയത്തു|ആ\\s*സമയത്ത|അതേ\\s*സമയത്ത്|അതേ\\s*സമയത്തു|അതേ\\s*സമയത്ത)",
        RegexOption.IGNORE_CASE
    )
    private val SAME_TASK_REF_RE = Regex(
        "(?:\\b(?:athum|athu\\s*thanne)\\b|അതും|അതുതന്നെ)",
        RegexOption.IGNORE_CASE
    )
    private val CORRECTION_PREFIX_RE = Regex(
        "^(?:അല്ല|അല്ലല്ല|അല്ലെങ്കിൽ|മാറ്റി|മാറ്റ്|alla+|no|not|actually|change(?:\\s+(?:it\\s+)?to)?|update(?:\\s+(?:it\\s+)?to)?|make\\s+it|move\\s+(?:it\\s+)?to)[\\s,.:;-]*",
        RegexOption.IGNORE_CASE
    )
    private val SLOT_CANCEL_RE = Regex(
        "^(?:cancel|stop|nevermind|never\\s*mind|forget\\s*it|no|venda+|vendaa|nirthu|ozhivakku|വേണ്ട|വേണ്ടാ|ക്യാൻസൽ|നിർത്തൂ|നിർത്തു|ഒഴിവാക്കൂ)[\\s,.!?]*$",
        RegexOption.IGNORE_CASE
    )
    private val CORRECTION_TRAILING_RE = Regex(
        "\\s*(?:ആക്കൂ|ആക്ക്|ആക്കണം|ആക്കിക്കോ|മാറ്റൂ|മാറ്റ്|സെറ്റ്\\s*ചെയ്യ്|സെറ്റ്\\s*ചെയ്യൂ|set\\s*cheyy\\w*|aakku|aakk|aakko|aakkanam|akku|akk|please|pls|plz|ക്ക്|ക്കു|ിന്|ിനു|ന്|നു)?\\s*$",
        RegexOption.IGNORE_CASE
    )

    // Negation scope: "alarm venda" / "no alarm" / "voice lude" disables alarm sound ONLY (voice-only reminder).
    private val ALARM_NEGATION_RE = Regex(
        "(?:\\b(?:no\\s+alarm|without\\s+alarm|alarm\\s*(?:sound\\s*|tone\\s*|ring\\s*)?(?:venda\\w*|vendaa|illathe|illa|alla|off|no|not)|voice[\\s-]*(?:only|lude|iloode|il|aayi|ayitt)|only\\s+voice)\\b|അലാറ?ം\\s*(?:ശബ്ദം\\s*)?(?:വേണ്ട|വേണ്ടാ|ഇല്ലാതെ|ഇല്ല|അല്ല)|വോയ്‌?സ്\\s*(?:മാത്രം|ലൂടെ|യിലൂടെ|ആയി)|ശബ്ദമില്ലാതെ)",
        RegexOption.IGNORE_CASE
    )

    // Words that select Wake-up Talk Mode (full-screen repeating TTS + alarm tone + DND bypass) by default.
    private val WAKEUP_MODE_RE = Regex(
        "(?:\\b(?:vilichunarth\\w*|vilich\\s*unarth\\w*|vilich\\w*\\s*kond\\s*irikk\\w*|ezhunelp\\w*|ezhunnelp\\w*|ezhunel\\w*|unart\\w*|enne\\s+vilik\\w*|alarm|alarms|wake\\s*me(?:\\s*up)?|paranjukondirikk\\w*|paranjondirikk\\w*|reply\\s+tharunn\\w*\\s+vare|reply\\s+thannal\\s+stop|ezhunelkk\\w*\\s+vare|uranga(?:a?the|n\\s+pov\\w*)\\s+vilik\\w*)\\b|വിളിച്ചുണർ|വിളിച്ചു\\s*കൊണ്ടിരിക്ക|വിളിച്ചുകൊണ്ടിരിക്ക|വിളിച്ചോണ്ടിരിക്ക|എഴുന്നേൽപ്പി|എഴുന്നേൽക്കുന്നത്\\s*വരെ|എഴുന്നേൽക്കുന്നതു\\s*വരെ|ഉറങ്ങാൻ\\s*പോവാതെ|ഉറങ്ങാതെ\\s*വിളിക്ക|ഉണർത്ത|എന്നെ\\s*വിളിക്ക|അലാറം|അലാറ|അലാം|പറഞ്ഞുകൊണ്ടിരിക്ക|പറഞ്ഞോണ്ടിരിക്ക|റിപ്ലൈ\\s*തരുന്നതു?\\s*വരെ)",
        RegexOption.IGNORE_CASE
    )

    private val YES_TOMORROW_CONFIRM_RE = Regex(
        "^(?:(?:yes|yeah|yep|yup|ok|okay|oke|okey|sure|done|go\\s*ahead|do\\s*it|set\\s*it|athe|aane|aa\\s*si|aa\\s*sheri|aa\\s*seri|aa\\s*chey\\w*|aa|sheri|seri|naale|tomorrow|chey\\w*|ok\\s*chey\\w*|yes\\s*chey\\w*|naale\\s+set\\s*cheyy\\w*|set\\s*chey\\w*|set\\s*cheythu|അതെ|ആണ്|ആ\\s*സി|ആ\\s*ശരി|ആ\\s*ചെയ്\\S*|ആ\\s*സെറ്റ്|ആ|ഓക്കേ|ഓക്കെ|ഒകെ|ഒക്കെ|ശരി|സെറ്റ്\\s*ചെയ്യ്|സെറ്റ്\\s*ചെയ്യൂ|സെറ്റ്\\s*ചെയ്യാം|സെറ്റ്|ചെയ്യൂ|ചെയ്യ്|ചെയ്|നാളെ|വേണം|മതി)[\\s,.!?]*)+$",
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
        "zero" to 0, "oh" to 0, "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
        "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12,
        "thirteen" to 13, "fourteen" to 14, "fifteen" to 15, "sixteen" to 16, "seventeen" to 17, "eighteen" to 18, "nineteen" to 19,
        "twenty" to 20, "twentyfive" to 25, "thirty" to 30, "thirtyfive" to 35,
        "forty" to 40, "fortyfive" to 45, "fifty" to 50, "fiftyfive" to 55,
        "oru" to 1, "onna" to 1, "onnu" to 1, "randu" to 2, "rand" to 2, "moonnu" to 3, "moonu" to 3,
        "naalu" to 4, "naal" to 4, "anju" to 5, "anj" to 5, "aaru" to 6, "aar" to 6,
        "ezhu" to 7, "ezh" to 7, "ettu" to 8, "ett" to 8, "onpathu" to 9, "ombathu" to 9, "onbathu" to 9,
        "pathu" to 10, "pathinonnu" to 11, "panthrandu" to 12, "pantrandu" to 12,
        "pathinanj" to 15, "pathinanchu" to 15, "pathinanch" to 15,
        "irupathu" to 20, "irupath" to 20, "irupathianju" to 25,
        "muppathu" to 30, "muppath" to 30, "muppathianju" to 35,
        "nalppathu" to 40, "nalpathu" to 40, "nalppathianju" to 45,
        "anpathu" to 50, "ampathu" to 50, "anpath" to 50, "ampath" to 50, "anpathianju" to 55,
        // Malayalam native number words & spoken variants.
        "പൂജ്യം" to 0, "ഒരു" to 1, "ഒന്ന്" to 1, "ഒന്നു" to 1, "രണ്ട്" to 2, "രണ്ടു" to 2, "മൂന്ന്" to 3, "മൂന്നു" to 3,
        "നാല്" to 4, "നാലു" to 4, "അഞ്ച്" to 5, "അഞ്ചു" to 5, "ആറ്" to 6, "ആറു" to 6,
        "ഏഴ്" to 7, "ഏഴു" to 7, "എട്ട്" to 8, "എട്ടു" to 8, "ഒൻപത്" to 9, "ഒൻപതു" to 9, "ഒമ്പത്" to 9, "ഒമ്പതു" to 9,
        "പത്ത്" to 10, "പത്തു" to 10, "പതിനൊന്ന്" to 11, "പതിനൊന്നു" to 11, "പന്ത്രണ്ട്" to 12, "പന്ത്രണ്ടു" to 12,
        "പതിനഞ്ച്" to 15, "പതിനഞ്ചു" to 15, "പതിനാറ്" to 16, "പതിനേഴ്" to 17, "പതിനെട്ട്" to 18, "പത്തൊൻപത്" to 19,
        "ഇരുപത്" to 20, "ഇരുപതു" to 20, "ഇരുപത്തിയഞ്ച്" to 25, "ഇരുപത്തഞ്ച്" to 25,
        "മുപ്പത്" to 30, "മുപ്പതു" to 30, "മുപ്പത്തിയഞ്ച്" to 35, "മുപ്പത്തഞ്ച്" to 35,
        "നാൽപ്പത്" to 40, "നാൽപ്പതു" to 40, "നാല്പത്" to 40, "നാല്പതു" to 40, "നാൽപ്പത്തിയഞ്ച്" to 45, "നാല്പത്തഞ്ച്" to 45,
        "അൻപത്" to 50, "അൻപതു" to 50, "അമ്പത്" to 50, "അമ്പതു" to 50, "അമ്പത്തിയഞ്ച്" to 55, "അൻപത്തിയഞ്ച്" to 55,
        // Malayalam-transliterated English number words (e.g. "നയൻ ഫിഫ്റ്റി" -> 9:50).
        "സീറോ" to 0, "വൺ" to 1, "ടു" to 2, "ത്രീ" to 3, "ഫോർ" to 4, "ഫൈവ്" to 5,
        "സിക്സ്" to 6, "സെവൻ" to 7, "എയ്റ്റ്" to 8, "എയിറ്റ്" to 8, "ഏയ്റ്റ്" to 8,
        "നയൻ" to 9, "നൈൻ" to 9, "ടെൻ" to 10, "ഇലവൻ" to 11, "ലവൻ" to 11,
        "ട്വൽവ്" to 12, "റ്റ്വൽവ്" to 12, "ട്വെൽവ്" to 12,
        "തേർട്ടീൻ" to 13, "ഫോർട്ടീൻ" to 14, "ഫിഫ്റ്റീൻ" to 15, "ഫിഫ്റ്റിൻ" to 15,
        "സിക്സ്റ്റീൻ" to 16, "സെവന്റീൻ" to 17, "എയ്റ്റീൻ" to 18, "നയന്റീൻ" to 19,
        "ട്വന്റി" to 20, "റ്റ്വന്റി" to 20, "ട്വെന്റി" to 20,
        "തേർട്ടി" to 30, "തേർടി" to 30, "തർട്ടി" to 30, "തെർട്ടി" to 30,
        "ഫോർട്ടി" to 40, "ഫോർടി" to 40, "ഫോട്ടി" to 40,
        "ഫിഫ്റ്റി" to 50, "ഫിഫ്ററി" to 50,
    )

    private val NUM_TOKEN = (
        listOf("\\d{1,3}") + NUMBER_WORDS.keys.sortedByDescending { it.length }.map { Regex.escape(it) }
    ).joinToString("|")

    data class RouteResult(
        val intent: String, // tool_time | tool_date | tool_battery | tool_reminder | tool_wakeup_alarm | tool_alarm_past | tool_alarm_failed
        val reply: String,
        val log: String,
        val speechReply: String = "",
    )

    private fun dualResult(intent: String, text: String, log: String, isMl: Boolean): RouteResult {
        if (!isMl || text.isBlank()) {
            return RouteResult(intent, text, log, text)
        }
        return RouteResult(
            intent = intent,
            reply = ManglishDisplay.toDisplayMalayalam(text),
            log = log,
            speechReply = ManglishDisplay.toSpeechMalayalam(text),
        )
    }

    data class ParsedReminder(
        val triggerAtMs: Long,
        val task: String,
        val speechText: String,
        val confirmReply: String,
        val isRelative: Boolean,
        val mode: String = MODE_REMINDER,
        val daily: Boolean = false,
        val voiceOnly: Boolean = false,
    )

    sealed class AlarmParseOutcome {
        data class Scheduled(val reminder: ParsedReminder) : AlarmParseOutcome()
        data class PastTime(
            val reply: String,
            val log: String,
            val hour24: Int,
            val minute: Int,
            val task: String,
            val mode: String,
            val useMl: Boolean,
            val style: String,
            val daily: Boolean = false,
            val voiceOnly: Boolean = false,
        ) : AlarmParseOutcome()
        data class MissingTime(
            val task: String,
            val daily: Boolean,
            val voiceOnly: Boolean,
            val mode: String,
            val period: String?,
            val style: String,
            val useMl: Boolean,
        ) : AlarmParseOutcome()
        data class MissingTask(
            val hour24: Int,
            val minute: Int,
            val period: String?,
            val daily: Boolean,
            val voiceOnly: Boolean,
            val mode: String,
            val style: String,
            val useMl: Boolean,
        ) : AlarmParseOutcome()
    }

    data class PendingReminderState(
        val ts: Long,
        val task: String,
        val daily: Boolean,
        val voiceOnly: Boolean,
        val mode: String,
        val period: String?,
        val hour24: Int?,
        val minute: Int?,
        val awaiting: String, // "time" | "task"
        val style: String,
    )

    data class LastReminderContext(
        val ts: Long,
        val id: Int,
        val task: String,
        val hour24: Int?,
        val minute: Int?,
        val period: String?,
        val daily: Boolean,
        val voiceOnly: Boolean,
        val mode: String,
    )

    private data class ParsedClock(
        val hourRaw: Int,
        val minute: Int,
        val period: String?,
        val matchedText: String,
        val normalizedHHmm: String,
    )

    private fun normalize(raw: String): String {
        return Normalizer.normalize(raw, Normalizer.Form.NFC)
            .replace("\u0d28\u0d4d\u200d", "\u0d7b")
            .replace("\u0d30\u0d4d\u200d", "\u0d7c")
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
            "വിളിച്ചുണർത്തണം" to "vilichunarthanam",
            "വിളിച്ചുണർത്തണേ" to "vilichunarthanam",
            "വിളിച്ചുണർത്തൂ" to "vilichunarthanam",
            "വിളിച്ചുണർത്ത്" to "vilichunarthanam",
            "എഴുന്നേൽപ്പിക്കണം" to "ezhunelppikkanam",
            "എഴുന്നേൽപ്പിക്കൂ" to "ezhunelppikkanam",
            "എഴുന്നേൽപ്പിക്ക്" to "ezhunelppikkanam",
            "ഉണർത്തണം" to "vilichunarthanam",
            "വിളിക്കണം" to "vilikkanam",
            "വിളിക്കണേ" to "vilikkanam",
            "വിളിക്കൂ" to "vilikku",
            "അലാറം" to "alarm",
            "അലാം" to "alarm",
            "വയ്ക്കുക" to "set",
            "വെക്കുക" to "set",
            "വെയ്ക്കുക" to "set",
            "വയ്ക്കണം" to "set",
            "വെക്കണം" to "set",
            "വയ്ക്കണേ" to "set",
            "വെക്കണേ" to "set",
            "വച്ചോ" to "set",
            "വെച്ചോ" to "set",
            "സെറ്റ് ചെയ്യുക" to "set",
            "സെറ്റ് ചെയ്യൂ" to "set",
            "സെറ്റ് ചെയ്യ്" to "set",
            "സെറ്റ്" to "set",
            "രാവിലെ" to "ravile",
            "നാളെ" to "naale",
            "ഇന്ന്" to "innu",
            "വൈകുന്നേരം" to "vaikunneram",
            "വൈകിട്ട്" to "vaikittu",
            "രാത്രി" to "rathri",
            "ഉച്ചയ്ക്ക്" to "uchakku",
            "ഉച്ച" to "uchakku",
            "ടൈമർ" to "timer",
            "ടൈമറ" to "timer",
            "ഇന്നത്തെ" to "innathe",
            "ആഴ്ച" to "aazhcha",
            "ചിലവ്" to "chilavu",
            "ചെലവ്" to "chilavu",
            "ചിലവുകൾ" to "chilavu",
            "ചെലവുകൾ" to "chilavu",
            "രൂപ" to "roopa",
            "ഓർമ്മപ്പെടുത്തൂ" to "remind",
            "ഓർമ്മപ്പെടുത്തണം" to "remind",
            "ഓർമ്മപ്പെടുത്തുക" to "remind",
            "ഓർമ്മപ്പെടുത്തണേ" to "remind",
            "ഓർമപ്പെടുത്തൂ" to "remind",
            "ഓർമപ്പെടുത്തണം" to "remind",
            "ഓർമ്മിപ്പിക്ക്" to "remind",
            "ഓർമിപ്പിക്ക്" to "remind",
            "മിനിറ്റ് കഴിഞ്ഞ്" to "minute kazhinju",
            "മിനിറ്റ് കഴിഞ്ഞു" to "minute kazhinju",
            "മിനുറ്റ് കഴിഞ്ഞ്" to "minute kazhinju",
            "മിനുറ്റ് കഴിഞ്ഞു" to "minute kazhinju",
            "മിനിട്ട് കഴിഞ്ഞ്" to "minute kazhinju",
            "മിനിട്ട് കഴിഞ്ഞു" to "minute kazhinju",
            "മിനിറ്റിന് ശേഷം" to "minute kazhinju",
            "മണിക്ക്" to "manikku",
            "മണിക്കു" to "manikku",
        )
        var out = text.lowercase(Locale.ROOT)
        for ((src, dst) in replacements) {
            out = out.replace(src, " $dst ")
        }
        return out.replace(Regex("\\s+"), " ").trim()
    }

    fun normalizedForMatch(raw: String): String =
        malayalamToManglishForMatch(stripWakeFiller(normalize(raw)))

    /** Normalizes Malayalam dative/fused time words (e.g. "ഒമ്പത് അമ്പതിന്" -> "ഒമ്പത് അമ്പത്", "ഫിഫ്റ്റിക്ക്" -> "ഫിഫ്റ്റി"). */
    private fun normalizeMalayalamTimeForms(text: String): String {
        val map = listOf(
            "ഒമ്പതമ്പതിന്" to "ഒമ്പത് അമ്പത്",
            "ഒമ്പതമ്പതിനു" to "ഒമ്പത് അമ്പത്",
            "ഒമ്പതമ്പത്" to "ഒമ്പത് അമ്പത്",
            "ഒൻപതമ്പതിന്" to "ഒൻപത് അമ്പത്",
            "ഒൻപതമ്പതിനു" to "ഒൻപത് അമ്പത്",
            "ഒൻപതമ്പത്" to "ഒൻപത് അമ്പത്",
            "അമ്പത്തിയഞ്ചിന്" to "അമ്പത്തിയഞ്ച്",
            "അൻപത്തിയഞ്ചിന്" to "അൻപത്തിയഞ്ച്",
            "നാൽപ്പത്തിയഞ്ചിന്" to "നാൽപ്പത്തിയഞ്ച്",
            "മുപ്പത്തിയഞ്ചിന്" to "മുപ്പത്തിയഞ്ച്",
            "ഇരുപത്തിയഞ്ചിന്" to "ഇരുപത്തിയഞ്ച്",
            "അമ്പതിന്" to "അമ്പത്", "അമ്പതിനു" to "അമ്പത്", "അമ്പത്ക്ക്" to "അമ്പത്", "അമ്പതക്ക്" to "അമ്പത്",
            "അൻപതിന്" to "അൻപത്", "അൻപതിനു" to "അൻപത്", "അൻപത്ക്ക്" to "അൻപത്",
            "നാൽപ്പതിന്" to "നാൽപ്പത്", "നാൽപ്പതിനു" to "നാൽപ്പത്", "നാല്പതിന്" to "നാല്പത്", "നാല്പതിനു" to "നാല്പത്",
            "മുപ്പതിന്" to "മുപ്പത്", "മുപ്പതിനു" to "മുപ്പത്",
            "ഇരുപതിന്" to "ഇരുപത്", "ഇരുപതിനു" to "ഇരുപത്",
            "പതിനഞ്ചിന്" to "പതിനഞ്ച്", "പതിനഞ്ചിനു" to "പതിനഞ്ച്",
            "പത്തിന്" to "പത്ത്", "പത്തിനു" to "പത്ത്",
            "അഞ്ചിന്" to "അഞ്ച്", "അഞ്ചിനു" to "അഞ്ച്",
            "പന്ത്രണ്ടിന്" to "പന്ത്രണ്ട്", "പതിനൊന്നിന്" to "പതിനൊന്ന്",
            "ഒമ്പതിന്" to "ഒമ്പത്", "ഒൻപതിന്" to "ഒൻപത്",
            "എട്ടിന്" to "എട്ട്", "ഏഴിന്" to "ഏഴ്", "ആറിന്" to "ആറ്",
            "നാലിന്" to "നാല്", "മൂന്നിന്" to "മൂന്ന്", "രണ്ടിന്" to "രണ്ട്", "ഒന്നിന്" to "ഒന്ന്",
            "ഫിഫ്റ്റിക്ക്" to "ഫിഫ്റ്റി", "ഫിഫ്റ്റിക്കു" to "ഫിഫ്റ്റി", "ഫിഫ്റ്റിന്" to "ഫിഫ്റ്റി", "ഫിഫ്റ്റിനു" to "ഫിഫ്റ്റി",
            "ഫോർട്ടിക്ക്" to "ഫോർട്ടി", "ഫോർട്ടിക്കു" to "ഫോർട്ടി", "ഫോർട്ടിന്" to "ഫോർട്ടി",
            "തേർട്ടിക്ക്" to "തേർട്ടി", "തേർട്ടിക്കു" to "തേർട്ടി", "തേർട്ടിന്" to "തേർട്ടി",
            "ട്വന്റിക്ക്" to "ട്വന്റി", "ട്വന്റിക്കു" to "ട്വന്റി", "ട്വന്റിന്" to "ട്വന്റി",
            "ഫിഫ്റ്റീനിന്" to "ഫിഫ്റ്റീൻ", "ഫിഫ്റ്റീൻക്ക്" to "ഫിഫ്റ്റീൻ",
            "ഫൈവിന്" to "ഫൈവ്", "ടെന്നിന്" to "ടെൻ",
        )
        var out = text
        for ((src, dst) in map) {
            out = out.replace(src, dst)
        }
        return out.replace(Regex("\\s+"), " ").trim()
    }

    /** Collapses STT split-digit times such as "9 5 0 50" -> "950" and "9 5 0" -> "950". */
    private fun normalizeSttSplitDigits(text: String): String {
        var out = text
        // "9 5 0 50" -> "950" (when trailing 2-digit minute repeats the last two single digits).
        out = out.replace(Regex("(?<!\\d)([0-2]?\\d)\\s+([0-5])\\s+(\\d)\\s+(\\d{2})(?!\\d)")) { m ->
            val d1 = m.groupValues[1]
            val d2 = m.groupValues[2]
            val d3 = m.groupValues[3]
            val tail = m.groupValues[4]
            if ("$d2$d3" == tail) "$d1$d2$d3" else "$d1 $tail"
        }
        // "9 5 0" -> "950"
        out = out.replace(Regex("(?<!\\d)([0-2]?\\d)\\s+([0-5])\\s+(\\d)(?!\\d)")) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}${m.groupValues[3]}"
        }
        return out.replace(Regex("\\s+"), " ").trim()
    }

    fun buildCommandDebugLog(
        source: String,
        rawText: String,
        intent: String,
        task: String = "",
        time: String = "",
        dbId: String = "",
        scheduled: Boolean = false,
        pendingState: String = "none",
        lastContext: String = "none",
        normalizedTime: String = "",
        action: String = "none",
        actionExecuted: Boolean = scheduled,
        oldTime: String = "",
        newTime: String = "",
    ): String {
        val norm = normalizedForMatch(rawText)
        val newT = newTime.ifBlank { normalizedTime }.ifBlank { "none" }
        val oldT = oldTime.ifBlank { "none" }
        return "source=$source, transcript=\"$rawText\", normalized=\"$norm\", intent=$intent, task=\"$task\", time=\"$time\", db_id=$dbId, scheduled=$scheduled, pending_action=[$pendingState], pending_state=[$pendingState], last_context=[$lastContext], action_executed=$actionExecuted, old_time=$oldT, new_time=$newT, normalized_time=${normalizedTime.ifBlank { "none" }}, action=$action"
    }

    fun buildTurnDebugLog(
        context: Context,
        source: String,
        rawText: String,
        intent: String,
        task: String = "",
        time: String = "",
        dbId: String = "",
        scheduled: Boolean = false,
        normalizedTime: String = "",
        action: String = "llm",
        actionExecuted: Boolean = scheduled,
        oldTime: String = "",
        newTime: String = "",
    ): String = buildCommandDebugLog(
        source = source,
        rawText = rawText,
        intent = intent,
        task = task,
        time = time,
        dbId = dbId,
        scheduled = scheduled,
        pendingState = formatPendingActionSummary(context),
        lastContext = formatLastContextSummary(context),
        normalizedTime = normalizedTime,
        action = action,
        actionExecuted = actionExecuted,
        oldTime = oldTime,
        newTime = newTime,
    )

    private val HAS_CREATE_VERB_RE = Regex(
        "\\b(?:ormippik\\w*|ormipik\\w*|ormippikkaan|ormikk\\w*|ormeppik\\w*|ormappik\\w*|ormpikk\\w*|ormupikk\\w*|ormakk\\w*|ormippa\\w*|urangikk\\w*|orangikk\\w*|urampikk\\w*|vilichunarth\\w*|ezhunelp\\w*|vilikkan\\w*|wake\\s*me|alarm\\s*(?:set|vekk\\w*|id\\w*)|set\\s*(?:an?\\s*)?alarm)\\b|അലാറം|വയ്ക്കുക|വെക്കുക|വെയ്ക്കുക|സെറ്റ്",
        RegexOption.IGNORE_CASE
    )
    private val HAS_TIME_EXPR_RE = Regex(
        "\\b\\d{1,2}[:.]\\d{2}\\s*(?:a\\.?m\\.?|p\\.?m\\.?|am|pm)?|(?<![\\d:.])\\d{3,4}(?:\\s*(?:a\\.?m\\.?|p\\.?m\\.?|am|pm|ക്ക്|ക്കു|ിന്|ിനു|ന്|നു|manikku|mani|nu|nnu|മണിക്ക്|മണി))|(?:^|\\s)\\d{1,2}\\s+\\d{2}(?:\\s*(?:a\\.?m\\.?|p\\.?m\\.?|am|pm|nu|nnu)|ക്ക്|ക്കു|ിന്|ിനു|ന്|നു)?(?=\\s|$|[.,!?])|\\b\\d+\\s*(?:seconds?|secs?|sec|minutes?|mins?|min|hours?|hrs?|hr|mani|manikku|manikk|nu|nnu|am|pm)\\b|\\b(?:ara|അര)\\b|(?:ഏഴ്|ഏഴു|എട്ട്|എട്ടു|അഞ്ച്|അഞ്ചു|ആറ്|ആറു|നാല്|നാലു|മൂന്ന്|മൂന്നു|രണ്ട്|രണ്ടു|ഒന്ന്|ഒന്നു|ഒൻപത്|ഒൻപതു|ഒമ്പത്|ഒമ്പതു|പത്ത്|പതിനൊന്ന്|പന്ത്രണ്ട്|വൺ|ടു|ത്രീ|ഫോർ|ഫൈവ്|സിക്സ്|സെവൻ|എയ്റ്റ്|എയിറ്റ്|നയൻ|നൈൻ|ടെൻ|ഇലവൻ|ട്വൽവ്|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve)\\s+(?:പതിനഞ്ച്|പതിനഞ്ചു|ഇരുപത്|ഇരുപത്തിയഞ്ച്|മുപ്പത്|മുപ്പത്തിയഞ്ച്|നാൽപ്പത്|നാല്പത്|നാൽപ്പത്തിയഞ്ച്|അൻപത്|അമ്പത്|അമ്പത്തിയഞ്ച്|പൂജ്യം|അഞ്ച്|പത്ത്|ഫിഫ്റ്റീൻ|ഫിഫ്റ്റിൻ|ട്വന്റി|റ്റ്വന്റി|തേർട്ടി|തേർടി|തർട്ടി|ഫോർട്ടി|ഫോർടി|ഫിഫ്റ്റി|fifteen|twenty|thirty|forty|fifty|ten|five)|ഒമ്പതമ്പത്|ഒൻപതമ്പത്|ആ\\s*സമയത്ത്|അതേ\\s*സമയത്ത്|aa\\s+samayath\\w*|athe\\s+samayath\\w*|same\\s+time|that\\s+time|മണി|മിനി|മിനു|മണിക്കൂർ|സെക്കൻഡ്",
        RegexOption.IGNORE_CASE
    )

    private fun isMalayalamPreferred(raw: String): Boolean =
        MALAYALAM_SCRIPT.containsMatchIn(raw) || MANGLISH_HINT.containsMatchIn(raw)

    /**
     * Routes a spoken/typed command deterministically before any LLM call.
     * Order: MEMORY DELETE -> MEMORY LIST -> MEMORY EXPLICIT SAVE ->
     *        EXPENSE -> PENDING ALARM CONFIRM -> ALARM/REMINDER CREATE ->
     *        ALARM/REMINDER CANCEL -> ALARM/REMINDER LIST ->
     *        TIME / DATE / BATTERY -> MEMORY AUTO-SAVE.
     * @param source `"service"` when called from WakeWordService, `"foreground"` when called from VoicePlugin.
     * @param prevUserText Optional previous user utterance for bare "ithu orkkuka" or follow-up alarm confirmation ("ആ ചെയ്" / "set cheythu").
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

        // 0c-timer. TIMER CANCEL / QUERY / SET (before expense & reminder so "10 minute timer vekku" never misroutes).
        if (TimerStore.isTimerCancel(cleaned, matchText)) {
            val had = TimerStore.cancel(context)
            val reply = if (useMl) (if (had) "ടൈമർ നിർത്തി." else "ഇപ്പോൾ ടൈമർ ഒന്നും നടക്കുന്നില്ല.")
            else (if (had) "Timer cancelled." else "No active timer.")
            val log = "timer:cancel had=$had source=$source"
            LocalActivityLog.append(context, "timer_cancel", "transcript=\"$rawText\" norm=\"$matchText\" intent=tool_timer_cancel had=$had")
            return dualResult("tool_timer_cancel", reply, log, useMl)
        }
        if (TimerStore.isTimerQuery(cleaned, matchText)) {
            val activeTimer = TimerStore.getActive(context)
            val reply = if (activeTimer == null) {
                if (useMl) "ഇപ്പോൾ ടൈമർ ഒന്നും നടക്കുന്നില്ല." else "No active timer running."
            } else {
                val remSec = ((activeTimer.endAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
                if (remSec <= 0L) {
                    if (useMl) "ടൈമർ കഴിഞ്ഞു." else "Timer has finished."
                } else if (useMl) {
                    "ടൈമറിൽ ${TimerStore.formatDurationMl(remSec)} ബാക്കിയുണ്ട്."
                } else {
                    "${TimerStore.formatDurationEn(remSec)} left on timer."
                }
            }
            val log = "timer:query active=${activeTimer != null} source=$source"
            LocalActivityLog.append(context, "timer_query", "transcript=\"$rawText\" norm=\"$matchText\" intent=tool_timer_query active=${activeTimer != null}")
            return dualResult("tool_timer_query", reply, log, useMl)
        }
        val parsedTimer = TimerStore.parseTimerSet(cleaned, matchText)
        if (parsedTimer != null) {
            val existing = TimerStore.getActive(context)
            val existingRem = existing?.let { ((it.endAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L) } ?: 0L
            if (existing != null && existingRem > 1L) {
                TimerStore.savePendingReplace(context, parsedTimer.durationSec, parsedTimer.label)
                val oldTxt = if (useMl) TimerStore.formatDurationMl(existingRem) else TimerStore.formatDurationEn(existingRem)
                val newTxt = if (useMl) TimerStore.formatDurationMl(parsedTimer.durationSec) else TimerStore.formatDurationEn(parsedTimer.durationSec)
                val reply = if (useMl) "ഇപ്പോൾ ഒരു ടൈമർ ($oldTxt ബാക്കി) നടക്കുന്നുണ്ട്. അത് മാറ്റി $newTxt ടൈമർ വയ്ക്കട്ടെ?"
                else "A timer ($oldTxt left) is already running. Replace it with a $newTxt timer?"
                val log = "timer:confirm_replace oldRem=${existingRem}s newDur=${parsedTimer.durationSec}s"
                LocalActivityLog.append(context, "timer_replace_prompt", "transcript=\"$rawText\" intent=tool_timer_confirm_replace $log")
                return dualResult("tool_timer_confirm_replace", reply, log, useMl)
            }
            val (created, err) = TimerStore.schedule(context, parsedTimer.durationSec, parsedTimer.label)
            if (created == null) {
                val reply = if (useMl) "ടൈമർ set ചെയ്യാൻ കഴിഞ്ഞില്ല ($err)." else "Failed to set timer ($err)."
                LocalActivityLog.append(context, "timer_failed", "transcript=\"$rawText\" norm=\"$matchText\" intent=tool_timer_failed err=$err")
                return dualResult("tool_timer_failed", reply, "timer:failed err=$err", useMl)
            }
            val durTxt = if (useMl) TimerStore.formatDurationMl(created.durationSec) else TimerStore.formatDurationEn(created.durationSec)
            val reply = if (useMl) "ശരി, $durTxt ടൈമർ set ചെയ്തു." else "Ok, timer set for $durTxt."
            val log = "timer:set id=${created.id} dur=${created.durationSec}s endAt=${created.endAtMs} verified=true"
            LocalActivityLog.append(context, "timer_set", "transcript=\"$rawText\" norm=\"$matchText\" intent=tool_timer_set id=${created.id} dur=${created.durationSec}s")
            return dualResult("tool_timer_set", reply, log, useMl)
        }

        // 0c-kadam. KADAM (debt) tracking — MUST run BEFORE undo/expense/income/balance/LLM!
        // Never creates income/expense entries or alters account balance / baakki.
        val kadamIntent = DebtStore.parseIntent(context, cleaned, matchText)
        if (kadamIntent != null) {
            return when (kadamIntent) {
                is DebtStore.KadamIntent.Add -> {
                    val saved = DebtStore.add(context, kadamIntent.person, kadamIntent.direction, kadamIntent.amount, kadamIntent.note)
                    val reply = DebtStore.spokenAdded(saved, useMl)
                    val log = "kadam:add id=${saved.id} person=${saved.person} dir=${saved.direction} amt=${DebtStore.formatAmount(saved.amount)} source=$source"
                    dualResult("tool_kadam_add", reply, log, useMl)
                }
                is DebtStore.KadamIntent.AskDirection -> {
                    DebtStore.savePending(context, kadamIntent.person, kadamIntent.amount, kadamIntent.note)
                    val reply = DebtStore.spokenAskDirection(useMl)
                    val log = "kadam:ask_dir person=${kadamIntent.person} amt=${DebtStore.formatAmount(kadamIntent.amount)} source=$source"
                    dualResult("tool_kadam_ask", reply, log, useMl)
                }
                is DebtStore.KadamIntent.ResolvePendingDirection -> {
                    val pending = DebtStore.getPending(context)
                    DebtStore.clearPending(context)
                    if (pending == null) {
                        val reply = if (useMl) "കടം വിവരം കിട്ടിയില്ല. വീണ്ടും പറയൂ." else "Kadam detail kittiyilla. Veendum parayu."
                        dualResult("tool_kadam_ask", reply, "kadam:pending_missing source=$source", useMl)
                    } else {
                        val saved = DebtStore.add(context, pending.person, kadamIntent.direction, pending.amount, pending.note)
                        val reply = DebtStore.spokenAdded(saved, useMl)
                        val log = "kadam:add_pending id=${saved.id} person=${saved.person} dir=${saved.direction} amt=${DebtStore.formatAmount(saved.amount)} source=$source"
                        dualResult("tool_kadam_add", reply, log, useMl)
                    }
                }
                is DebtStore.KadamIntent.CancelPending -> {
                    DebtStore.clearPending(context)
                    val reply = if (useMl) "ശരി, കടം സേവ് ചെയ്തില്ല." else "Ok, kadam save cheythilla."
                    dualResult("tool_kadam_cancel", reply, "kadam:pending_cancelled source=$source", useMl)
                }
                is DebtStore.KadamIntent.SettleAll -> {
                    val res = DebtStore.settlePerson(context, kadamIntent.person)
                    val reply = DebtStore.spokenSettled(res, useMl)
                    val log = "kadam:settle_all person=${res.person} count=${res.settledCount} source=$source"
                    dualResult("tool_kadam_settle", reply, log, useMl)
                }
                is DebtStore.KadamIntent.PartialPayment -> {
                    val res = DebtStore.applyPayment(context, kadamIntent.person, kadamIntent.amount, kadamIntent.direction)
                    val reply = DebtStore.spokenPayment(res, useMl)
                    val log = "kadam:payment person=${res.person} dir=${res.direction} paid=${DebtStore.formatAmount(res.paidAmount)} rem=${DebtStore.formatAmount(res.remainingTotal)} source=$source"
                    dualResult("tool_kadam_payment", reply, log, useMl)
                }
                is DebtStore.KadamIntent.QueryPerson -> {
                    val reply = DebtStore.spokenQueryPerson(context, kadamIntent.person, useMl)
                    val log = "kadam:query_person person=${kadamIntent.person} source=$source"
                    dualResult("tool_kadam_query", reply, log, useMl)
                }
                is DebtStore.KadamIntent.QueryAll -> {
                    val reply = DebtStore.spokenQueryAll(context, useMl)
                    val log = "kadam:query_all source=$source"
                    dualResult("tool_kadam_query", reply, log, useMl)
                }
            }
        }

        // 0c-undo. UNDO last financial entry today (income OR expense, whichever was last).
        // Never undoes account balance set/add or debts.
        if (ExpenseStore.isUndoQuery(cleaned, matchText)) {
            val removed = ExpenseStore.undoLastFinancialToday(context)
            val reply = ExpenseStore.spokenUndoResult(context, removed, useMl)
            val log = if (removed == null) {
                "undo:empty source=$source"
            } else {
                "undo:removed id=${removed.id} type=${removed.type} item=${removed.itemOriginal} amt=${ExpenseStore.formatAmount(removed.amount)} baakki=${ExpenseStore.formatAmount(ExpenseStore.balanceForDate(context))} source=$source"
            }
            return dualResult("tool_expense_undo", reply, log, useMl)
        }

        // 0c-exp-confirm. PENDING HIGH-QTY EXPENSE SANITY GUARD CONFIRM (Rule 7).
        val pendingExpConfirm = ExpenseStore.getPendingConfirm(context)
        if (pendingExpConfirm != null) {
            if (ExpenseStore.isConfirmYes(cleaned)) {
                ExpenseStore.clearPendingConfirm(context)
                val batch = ExpenseStore.saveBatchWithDedup(context, pendingExpConfirm.rawUtterance, pendingExpConfirm.items)
                if (batch.deduplicated) {
                    val reply = if (useMl) "ഇത് നേരത്തെ സേവ് ചെയ്തിട്ടുണ്ട്." else "Already saved just now."
                    return dualResult("tool_expense_dedup", reply, "expense:dedup_skip source=$source", useMl)
                }
                val reply = ExpenseStore.spokenSaveSummary(context, batch.saved, useMl)
                val log = "expense:high_qty_confirmed count=${batch.saved.size} source=$source"
                ReminderDebugLog.append(context, log)
                return dualResult("tool_expense_add", reply, log, useMl)
            }
            if (ExpenseStore.isConfirmNo(cleaned)) {
                ExpenseStore.clearPendingConfirm(context)
                val todayTotal = ExpenseStore.formatAmount(ExpenseStore.totalForDate(context))
                val reply = if (useMl) "ശരി, സേവ് ചെയ്തില്ല. ഇന്നത്തെ ആകെ $todayTotal രൂപ." else "Ok, did not save. Total ippo $todayTotal roopa."
                return dualResult("tool_expense_cancelled", reply, "expense:high_qty_cancelled source=$source", useMl)
            }
            ExpenseStore.clearPendingConfirm(context)
        }

        // 0c-exp-clear. CLEAR EXPENSE DB ("clear db", "clear all expenses", "ellam delete cheyy").
        if (ExpenseStore.isClearAllQuery(cleaned, matchText)) {
            val deleted = ExpenseStore.clearAll(context)
            val total = ExpenseStore.formatAmount(ExpenseStore.totalForDate(context))
            val reply = if (useMl) "ചിലവ് ഡാറ്റാബേസ് ക്ലിയർ ചെയ്തു ($deleted എൻട്രി ഡിലീറ്റ് ചെയ്തു). ഇന്നത്തെ ആകെ $total രൂപ."
            else "Cleared expense DB ($deleted entries deleted). Total ippo $total roopa."
            return dualResult("tool_expense_clear", reply, "expense:clear_all deleted=$deleted total=$total source=$source", useMl)
        }
        if (ExpenseStore.isClearTodayQuery(cleaned, matchText)) {
            val deleted = ExpenseStore.clearDate(context)
            val total = ExpenseStore.formatAmount(ExpenseStore.totalForDate(context))
            val reply = if (useMl) "ഇന്നത്തെ ചിലവുകൾ ക്ലിയർ ചെയ്തു ($deleted എൻട്രി ഡിലീറ്റ് ചെയ്തു). ഇന്നത്തെ ആകെ $total രൂപ."
            else "Cleared today's expenses ($deleted entries deleted). Total ippo $total roopa."
            return dualResult("tool_expense_clear", reply, "expense:clear_today deleted=$deleted total=$total source=$source", useMl)
        }

        // 0c-exp-set. SET TOTAL FOR ITEM ("Cigarette 2 ennam ullu athaanu 26 roopa" -> replace today's cigarette entries).
        val setTotalReq = ExpenseStore.parseSetItemTotal(context, cleaned)
        if (setTotalReq != null) {
            val res = ExpenseStore.replaceItemEntriesForDate(
                context = context,
                canonical = setTotalReq.canonical,
                original = setTotalReq.original,
                qty = setTotalReq.qty,
                amount = setTotalReq.amount,
                category = setTotalReq.category,
            )
            val qtyPartEn = if (res.item.qty != null) " ${ExpenseStore.formatAmount(res.item.qty)} ennam," else ""
            val qtyPartMl = if (res.item.qty != null) " ${ExpenseStore.formatAmount(res.item.qty)} എണ്ണം," else ""
            val amtStr = ExpenseStore.formatAmount(res.item.amount)
            val todayTotal = ExpenseStore.formatAmount(ExpenseStore.totalForDate(context))
            val reply = if (useMl) {
                "അപ്ഡേറ്റ് ചെയ്തു: ഇന്ന് ${res.item.itemCanonical}$qtyPartMl $amtStr രൂപ. ഇന്നത്തെ ആകെ $todayTotal രൂപ."
            } else {
                "Update cheythu: innu ${res.item.itemCanonical}$qtyPartEn $amtStr roopa. Total ippo $todayTotal."
            }
            val log = "expense:set_total id=${res.item.id} item=${res.item.itemCanonical} replaced=${res.replacedCount} qty=${res.item.qty ?: "null"} amount=$amtStr total=$todayTotal source=$source"
            return dualResult("tool_expense_correct", reply, log, useMl)
        }

        // 0c-exp-corr. EXPENSE AMOUNT/QTY CORRECTION ("50 alla 13", "13 cigarette alla, 13 roopayude 2 cigarette aanu", "Cigarette alla, 2 cigarette aanu").
        // Runs before reminder inline correction; strictly rejects clock times (":" / മണി / രാത്രി / രാവിലെ).
        val expCorr = ExpenseStore.parseAmountCorrection(context, cleaned)
        if (expCorr != null) {
            val res = ExpenseStore.applyAmountCorrection(
                context = context,
                newAmount = expCorr.newAmount,
                expectedOldAmount = expCorr.expectedOld,
                targetCanonical = expCorr.targetCanonical,
                newQty = expCorr.newQty,
            )
            val todayTotal = ExpenseStore.formatAmount(ExpenseStore.totalForDate(context))
            if (res.targetMissing || res.item == null) {
                val targetName = expCorr.targetCanonical ?: "expense"
                val reply = if (useMl) "എഡിറ്റ് ചെയ്യാൻ ഇന്ന് $targetName ഇല്ല. ഇന്നത്തെ ആകെ $todayTotal രൂപ."
                else "Edit cheyyan innu $targetName illa. Total $todayTotal."
                return dualResult("tool_expense_correct", reply, "expense:correct_none target=$targetName source=$source", useMl)
            }
            val oldAmtStr = ExpenseStore.formatAmount(res.oldAmount)
            val newAmtStr = ExpenseStore.formatAmount(res.newAmount)
            val oldQty = res.oldQty
            val newQty = res.newQty
            val qtyChanged = oldQty != null && newQty != null && Math.abs(oldQty - newQty) >= 0.01
            val reply = when {
                res.alreadySame && newQty != null && expCorr.newQty != null -> {
                    val qStr = ExpenseStore.formatAmount(newQty)
                    if (useMl) "നേരത്തെ തന്നെ ${res.item.itemCanonical} $qStr എണ്ണം, $newAmtStr രൂപയാണ്. ഇന്നത്തെ ആകെ $todayTotal രൂപ."
                    else "Already ${res.item.itemCanonical} qty$qStr, amount$newAmtStr aanu. Total $todayTotal."
                }
                res.alreadySame -> {
                    if (useMl) "നേരത്തെ തന്നെ $newAmtStr രൂപയാണ്: ${res.item.itemCanonical} $newAmtStr രൂപ. ഇന്നത്തെ ആകെ $todayTotal രൂപ."
                    else "Already $newAmtStr aanu: ${res.item.itemCanonical} $newAmtStr roopa. Total $todayTotal."
                }
                qtyChanged -> {
                    val oq = ExpenseStore.formatAmount(oldQty!!)
                    val nq = ExpenseStore.formatAmount(newQty!!)
                    if (useMl) "എഡിറ്റ് ചെയ്തു: ${res.item.itemCanonical} qty$oq -> qty$nq, $newAmtStr രൂപ. ഇന്നത്തെ ആകെ $todayTotal രൂപ."
                    else "Edit cheythu: ${res.item.itemCanonical} qty$oq -> qty$nq, amount$newAmtStr. Total $todayTotal."
                }
                else -> {
                    if (useMl) "എഡിറ്റ് ചെയ്തു: ${res.item.itemCanonical} $oldAmtStr -> $newAmtStr. ഇന്നത്തെ ആകെ $todayTotal രൂപ."
                    else "Edit cheythu: ${res.item.itemCanonical} $oldAmtStr -> $newAmtStr. Total $todayTotal."
                }
            }
            val log = "expense:corrected id=${res.item.id} item=${res.item.itemCanonical} oldQty=${oldQty ?: "null"} newQty=${newQty ?: "null"} old=$oldAmtStr new=$newAmtStr alreadySame=${res.alreadySame} todayTotal=$todayTotal source=$source"
            return dualResult("tool_expense_correct", reply, log, useMl)
        }

        // 0c-exp-rename. RENAME LAST ENTRY ITEM ONLY ("Cold boost ennanu" after "cold boos"; amount unchanged).
        val renameNew = ExpenseStore.parseRenameLast(context, cleaned)
        if (renameNew != null) {
            val res = ExpenseStore.renameLastEntry(context, renameNew)
            if (res.item != null) {
                val amtStr = ExpenseStore.formatAmount(res.item.amount)
                val todayTotal = ExpenseStore.formatAmount(ExpenseStore.totalForDate(context))
                val reply = if (useMl) {
                    "പേര് മാറ്റി: ${res.oldName} -> ${res.newName} ($amtStr രൂപ). ഇന്നത്തെ ആകെ $todayTotal രൂപ."
                } else {
                    "Rename cheythu: ${res.oldName} -> ${res.newName} ($amtStr roopa). Total ippo $todayTotal."
                }
                val log = "expense:renamed id=${res.item.id} old=${res.oldName} new=${res.newName} amount=$amtStr total=$todayTotal source=$source"
                return dualResult("tool_expense_rename", reply, log, useMl)
            }
        }

        // 0c-exp-del. DELETE BY ITEM ("Cigarette ellam delete cheyy", "Cold Boos delete cheyy").
        val delItemReq = ExpenseStore.parseDeleteItem(context, cleaned, matchText)
        if (delItemReq != null) {
            val res = ExpenseStore.deleteItemInRange(context, delItemReq.canonical, delItemReq.range)
            val todayTotal = ExpenseStore.formatAmount(ExpenseStore.totalForDate(context))
            val reply = if (res.deletedCount == 0) {
                val rangeLbl = if (useMl) res.range.labelMl else res.range.labelEn
                if (useMl) "$rangeLbl ${res.canonical} ഇല്ല. ഇന്നത്തെ ആകെ $todayTotal രൂപ."
                else "$rangeLbl ${res.canonical} illa. Total ippo $todayTotal."
            } else {
                if (useMl) "${res.deletedCount} ${res.canonical} ഡിലീറ്റ് ചെയ്തു. ഇന്നത്തെ ആകെ $todayTotal രൂപ."
                else "Deleted ${res.deletedCount} ${res.canonical}. Total ippo $todayTotal."
            }
            val log = "expense:delete_item item=${res.canonical} deleted=${res.deletedCount} total=$todayTotal source=$source"
            return dualResult("tool_expense_delete", reply, log, useMl)
        }

        // 0c-ctx. PENDING REMINDER SLOT FILL & TIME CORRECTION (5-minute TTL).
        // Runs BEFORE expense parsing and LLM so replies like "നയൻ ഫിഫ്റ്റി", "9:50", "950ക്ക്", "രാത്രി", "അല്ല 9:50"
        // NEVER leak to the LLM or get misrouted as expenses.
        val isOtherToolQuery = isTimeQuery(lower, cleaned) ||
            isDateQuery(lower, cleaned) ||
            isBatteryQuery(lower, cleaned) ||
            isTodayRemindersQuery(matchText, cleaned) ||
            isReminderListQuery(matchText, cleaned) ||
            isMemoryListQuery(matchText, cleaned) ||
            ExpenseStore.isProfitQuery(cleaned, matchText) ||
            ExpenseStore.isDeleteLastQuery(cleaned, matchText) ||
            ExpenseStore.isClearAllQuery(cleaned, matchText) ||
            ExpenseStore.isClearTodayQuery(cleaned, matchText) ||
            ExpenseStore.parseDeleteItem(context, cleaned, matchText) != null ||
            ExpenseStore.parseItemQuery(cleaned, matchText, context) != null ||
            ExpenseStore.parseRepeatItem(cleaned) != null ||
            ExpenseStore.isTodayQuery(cleaned, matchText) ||
            ExpenseStore.isWeekQuery(cleaned, matchText) ||
            ExpenseStore.isTodayListQuery(cleaned, matchText) ||
            ExpenseStore.isMonthlyQuery(cleaned)

        val pendingRem = getPendingReminder(context)
        if (pendingRem != null && !isOtherToolQuery) {
            if (SLOT_CANCEL_RE.matches(cleaned)) {
                clearPendingReminder(context)
                val reply = if (useMl || pendingRem.style != "en") "ശരി, റിമൈൻഡർ വേണ്ടെന്നു വെച്ചു." else "Ok, cancelled that reminder."
                val log = buildTurnDebugLog(context, source, rawText, intent = "reminder_cancelled", action = "fill_slot", scheduled = false)
                ReminderDebugLog.append(context, log)
                LocalActivityLog.append(context, "reminder_slot_cancelled", log)
                return dualResult("tool_reminder_cancel", reply, log, useMl || pendingRem.style != "en")
            }
            val strippedPending = cleaned.replace(CORRECTION_PREFIX_RE, "").trim()
            val pendingUseMl = useMl || pendingRem.style != "en"
            val explicitNewCreate = STRONG_CREATE_VERB_RE.containsMatchIn(cleaned) || STRONG_CREATE_VERB_RE.containsMatchIn(matchText)
            if (pendingRem.awaiting == "time" && !explicitNewCreate) {
                val filledClock = parseStandaloneTime(strippedPending, pendingRem.period)
                if (filledClock != null) {
                    val periodEff = filledClock.period ?: pendingRem.period
                    val explicitTomorrow = Regex("\\b(tomorrow|naale)\\b|നാളെ", RegexOption.IGNORE_CASE).containsMatchIn(matchText)
                    val explicitToday = Regex("\\b(today|innu)\\b|ഇന്ന്", RegexOption.IGNORE_CASE).containsMatchIn(matchText)
                    val dailyEff = pendingRem.daily || DAILY_RE.containsMatchIn(cleaned)
                    val slotOutcome = buildClockOutcome(
                        fullText = cleaned,
                        hourRaw = filledClock.hourRaw,
                        minute = filledClock.minute,
                        taskRaw = pendingRem.task,
                        periodHint = periodEff,
                        explicitTomorrow = explicitTomorrow,
                        explicitToday = explicitToday,
                        nowMs = System.currentTimeMillis(),
                        style = pendingRem.style,
                        mode = pendingRem.mode,
                        daily = dailyEff,
                        voiceOnly = pendingRem.voiceOnly,
                    )
                    if (slotOutcome is AlarmParseOutcome.Scheduled) {
                        clearPendingReminder(context)
                        return scheduleAndConfirm(
                            context,
                            slotOutcome.reminder,
                            source,
                            pendingUseMl,
                            rawTranscript = rawText,
                            normalizedText = matchText,
                            action = "fill_slot",
                            normalizedTime = filledClock.normalizedHHmm,
                            periodHint = periodEff,
                        )
                    } else if (slotOutcome is AlarmParseOutcome.PastTime) {
                        clearPendingReminder(context)
                        savePendingClarify(context, slotOutcome)
                        saveLastReminderContext(context, id = -1, task = slotOutcome.task, hour24 = slotOutcome.hour24, minute = slotOutcome.minute, period = periodEff, daily = slotOutcome.daily, voiceOnly = slotOutcome.voiceOnly, mode = slotOutcome.mode)
                        val log = buildTurnDebugLog(context, source, rawText, intent = "tool_alarm_past", task = slotOutcome.task, normalizedTime = filledClock.normalizedHHmm, action = "fill_slot", scheduled = false)
                        ReminderDebugLog.append(context, log)
                        LocalActivityLog.append(context, "alarm_past_time", log)
                        return dualResult("tool_alarm_past", slotOutcome.reply, log, slotOutcome.useMl)
                    }
                }
                val onlyPeriod = detectDayPeriod(matchText) ?: detectDayPeriod(cleaned)
                if (onlyPeriod != null && isPurePeriodUtterance(strippedPending)) {
                    val updatedPending = pendingRem.copy(ts = System.currentTimeMillis(), period = onlyPeriod)
                    savePendingReminder(context, updatedPending)
                    val pLabel = periodLabelMl(onlyPeriod)
                    val reply = if (pendingUseMl) "$pLabel ഏത് സമയത്താണ് '${pendingRem.task}' ഓർമ്മിപ്പിക്കേണ്ടത്?" else "What time in the ${periodLabelEn(onlyPeriod)} should I remind you to ${pendingRem.task}?"
                    val log = buildTurnDebugLog(context, source, rawText, intent = "reminder_slot_period", task = pendingRem.task, action = "fill_slot", scheduled = false)
                    ReminderDebugLog.append(context, log)
                    LocalActivityLog.append(context, "reminder_slot_period", log)
                    return dualResult("tool_reminder_clarify", reply, log, pendingUseMl)
                }
            } else if (pendingRem.awaiting == "task" && !explicitNewCreate) {
                val extraClock = parseClockExpression(cleaned, pendingRem.period, allowBareCompact = false)
                val taskRaw = if (extraClock != null) cleaned.replace(extraClock.matchedText, " ") else cleaned
                val cleanedTask = cleanTask(taskRaw)
                if (cleanedTask.length >= 2) {
                    val hRaw = extraClock?.hourRaw ?: pendingRem.hour24 ?: return null
                    val mVal = extraClock?.minute ?: pendingRem.minute ?: 0
                    val pEff = extraClock?.period ?: pendingRem.period
                    val slotOutcome = buildClockOutcome(
                        fullText = cleaned,
                        hourRaw = hRaw,
                        minute = mVal,
                        taskRaw = cleanedTask,
                        periodHint = pEff,
                        explicitTomorrow = false,
                        explicitToday = false,
                        nowMs = System.currentTimeMillis(),
                        style = pendingRem.style,
                        mode = pendingRem.mode,
                        daily = pendingRem.daily || DAILY_RE.containsMatchIn(cleaned),
                        voiceOnly = pendingRem.voiceOnly,
                    )
                    if (slotOutcome is AlarmParseOutcome.Scheduled) {
                        clearPendingReminder(context)
                        val normHHmm = extraClock?.normalizedHHmm ?: formatHHmm(resolveHour24(hRaw, pEff) ?: hRaw, mVal)
                        return scheduleAndConfirm(
                            context,
                            slotOutcome.reminder,
                            source,
                            pendingUseMl,
                            rawTranscript = rawText,
                            normalizedText = matchText,
                            action = "fill_slot",
                            normalizedTime = normHHmm,
                            periodHint = pEff,
                        )
                    }
                }
            }
        }

        val lastCtx = getLastReminderContext(context)
        val hasCreateVerb = STRONG_CREATE_VERB_RE.containsMatchIn(cleaned) || STRONG_CREATE_VERB_RE.containsMatchIn(matchText)
        if (!hasCreateVerb && !isOtherToolQuery) {
            val inlineMatch = INLINE_CORRECTION_RE.find(cleaned)
            if (inlineMatch != null) {
                val before = cleaned.substring(0, inlineMatch.range.first).trim()
                val after = cleaned.substring(inlineMatch.range.last + 1).trim()
                val beforeNorm = malayalamToManglishForMatch(before)
                val beforePeriod = detectDayPeriod(beforeNorm) ?: detectDayPeriod(before)
                val oldClock = if (before.isNotBlank()) {
                    parseClockExpression(before, beforePeriod ?: lastCtx?.period, allowBareCompact = true, allowBareHourOnly = true)
                } else null
                val newPeriodSeed = beforePeriod ?: lastCtx?.period
                val newClockRaw = parseStandaloneTime(after, newPeriodSeed)
                if (newClockRaw != null && (oldClock != null || lastCtx != null || isPureTimeUtterance(after, newClockRaw.matchedText, true))) {
                    val pendingDb = readPendingReminders(context)
                    val targetObj = when {
                        lastCtx != null && lastCtx.id > 0 && pendingDb.any { it.optInt("id", -1) == lastCtx.id } ->
                            pendingDb.first { it.optInt("id", -1) == lastCtx.id }
                        oldClock != null -> pendingDb.asReversed().firstOrNull { obj ->
                            val oc = localCal(obj.optLong("at", 0L))
                            val oh24 = oc.get(Calendar.HOUR_OF_DAY)
                            val om = oc.get(Calendar.MINUTE)
                            val wantH24 = resolveHour24(oldClock.hourRaw, oldClock.period) ?: oldClock.hourRaw
                            (oh24 == wantH24 || oh24 % 12 == oldClock.hourRaw % 12) && om == oldClock.minute
                        } ?: pendingDb.lastOrNull()
                        else -> pendingDb.lastOrNull()
                    }
                    if (targetObj != null) {
                        val targetId = targetObj.optInt("id", -1)
                        val oldCal = localCal(targetObj.optLong("at", 0L))
                        val oldH24 = oldCal.get(Calendar.HOUR_OF_DAY)
                        val oldMin = oldCal.get(Calendar.MINUTE)
                        val oldTimeStr = formatHHmm(oldH24, oldMin)
                        val inferredPeriod = when {
                            oldH24 >= 19 || oldH24 <= 3 -> "night"
                            oldH24 >= 12 -> "pm"
                            else -> "am"
                        }
                        val pEff = newClockRaw.period ?: beforePeriod ?: lastCtx?.period ?: inferredPeriod
                        val h24 = resolveHour24(newClockRaw.hourRaw, pEff) ?: newClockRaw.hourRaw
                        val normHHmm = formatHHmm(h24, newClockRaw.minute)
                        val targetTask = targetObj.optString("task", lastCtx?.task.orEmpty()).ifBlank { "ഓർമ്മിപ്പിക്കൽ" }
                        val targetDaily = targetObj.optBoolean("daily", lastCtx?.daily == true)
                        val targetVoiceOnly = targetObj.optBoolean("voiceOnly", lastCtx?.voiceOnly ?: true)
                        val targetMode = targetObj.optString("mode", lastCtx?.mode ?: MODE_REMINDER)
                        val corrUseMl = useMl || MALAYALAM_SCRIPT.containsMatchIn(targetTask)
                        val slotOutcome = buildClockOutcome(
                            fullText = cleaned,
                            hourRaw = newClockRaw.hourRaw,
                            minute = newClockRaw.minute,
                            taskRaw = targetTask,
                            periodHint = pEff,
                            explicitTomorrow = false,
                            explicitToday = false,
                            nowMs = System.currentTimeMillis(),
                            style = if (corrUseMl) "ml" else "en",
                            mode = targetMode,
                            daily = targetDaily,
                            voiceOnly = targetVoiceOnly,
                        )
                        if (slotOutcome is AlarmParseOutcome.Scheduled) {
                            clearPendingReminder(context)
                            return scheduleAndConfirm(
                                context,
                                slotOutcome.reminder,
                                source,
                                corrUseMl,
                                rawTranscript = rawText,
                                normalizedText = matchText,
                                action = "update",
                                forceUpdateId = targetId,
                                normalizedTime = normHHmm,
                                periodHint = pEff,
                                oldTime = oldTimeStr,
                            )
                        } else if (slotOutcome is AlarmParseOutcome.PastTime) {
                            val nextSlot = computeClockSlot(slotOutcome.hour24, slotOutcome.minute, pEff, explicitTomorrow = true, explicitToday = false, nowMs = System.currentTimeMillis())
                            val triggerAtMs = (nextSlot as? ClockSlot.Upcoming)?.triggerAtMs ?: (System.currentTimeMillis() + 60_000L)
                            val forced = makeScheduledReminder(
                                triggerAtMs,
                                slotOutcome.task,
                                System.currentTimeMillis(),
                                slotOutcome.style,
                                slotOutcome.mode,
                                isRelative = false,
                                daily = slotOutcome.daily,
                                voiceOnly = slotOutcome.voiceOnly,
                            )
                            clearPendingReminder(context)
                            return scheduleAndConfirm(
                                context,
                                forced,
                                source,
                                corrUseMl,
                                rawTranscript = rawText,
                                normalizedText = matchText,
                                action = "update",
                                forceUpdateId = targetId,
                                normalizedTime = normHHmm,
                                periodHint = pEff,
                                oldTime = oldTimeStr,
                            )
                        }
                    }
                }
            }

            // Standalone correction (e.g. "അല്ല നയൻ ഫിഫ്റ്റി" or "നയൻ ഫിഫ്റ്റി" right after setting a reminder).
            val hasCorrPrefix = CORRECTION_PREFIX_RE.containsMatchIn(cleaned)
            if (lastCtx != null || hasCorrPrefix) {
                val corrCore = cleaned.replace(CORRECTION_PREFIX_RE, "").trim()
                val corrClock = parseStandaloneTime(corrCore, lastCtx?.period)
                if (corrClock != null && isPureTimeUtterance(corrCore, corrClock.matchedText, hasCorrPrefix)) {
                    val pendingDb = readPendingReminders(context)
                    val targetObj = when {
                        lastCtx != null && lastCtx.id > 0 -> pendingDb.firstOrNull { it.optInt("id", -1) == lastCtx.id }
                        hasCorrPrefix -> pendingDb.lastOrNull()
                        else -> null
                    }
                    val targetId = targetObj?.optInt("id", -1) ?: -1
                    val oldTimeStr = targetObj?.let {
                        val oc = localCal(it.optLong("at", 0L))
                        formatHHmm(oc.get(Calendar.HOUR_OF_DAY), oc.get(Calendar.MINUTE))
                    } ?: lastCtx?.let { ctx ->
                        if (ctx.hour24 != null && ctx.minute != null) formatHHmm(ctx.hour24, ctx.minute) else ""
                    }.orEmpty()
                    val inferredPeriod = targetObj?.let {
                        val h = localCal(it.optLong("at", 0L)).get(Calendar.HOUR_OF_DAY)
                        if (h >= 19 || h <= 3) "night" else if (h >= 12) "pm" else "am"
                    }
                    val pEff = corrClock.period ?: lastCtx?.period ?: inferredPeriod
                    val h24 = resolveHour24(corrClock.hourRaw, pEff) ?: corrClock.hourRaw
                    val normHHmm = formatHHmm(h24, corrClock.minute)
                    val targetTask = targetObj?.optString("task", lastCtx?.task.orEmpty()).orEmpty().ifBlank { lastCtx?.task.orEmpty() }
                    val targetDaily = targetObj?.optBoolean("daily", lastCtx?.daily == true) ?: (lastCtx?.daily == true)
                    val targetVoiceOnly = targetObj?.optBoolean("voiceOnly", lastCtx?.voiceOnly ?: true) ?: (lastCtx?.voiceOnly ?: true)
                    val targetMode = targetObj?.optString("mode", lastCtx?.mode ?: MODE_REMINDER) ?: (lastCtx?.mode ?: MODE_REMINDER)
                    val corrUseMl = useMl || MALAYALAM_SCRIPT.containsMatchIn(targetTask)
                    if (targetId > 0 && targetTask.isNotBlank()) {
                        val slotOutcome = buildClockOutcome(
                            fullText = cleaned,
                            hourRaw = corrClock.hourRaw,
                            minute = corrClock.minute,
                            taskRaw = targetTask,
                            periodHint = pEff,
                            explicitTomorrow = false,
                            explicitToday = false,
                            nowMs = System.currentTimeMillis(),
                            style = if (corrUseMl) "ml" else "en",
                            mode = targetMode,
                            daily = targetDaily,
                            voiceOnly = targetVoiceOnly,
                        )
                        if (slotOutcome is AlarmParseOutcome.Scheduled) {
                            clearPendingReminder(context)
                            return scheduleAndConfirm(
                                context,
                                slotOutcome.reminder,
                                source,
                                corrUseMl,
                                rawTranscript = rawText,
                                normalizedText = matchText,
                                action = "update",
                                forceUpdateId = targetId,
                                normalizedTime = normHHmm,
                                periodHint = pEff,
                                oldTime = oldTimeStr,
                            )
                        } else if (slotOutcome is AlarmParseOutcome.PastTime) {
                            val nextSlot = computeClockSlot(slotOutcome.hour24, slotOutcome.minute, pEff, explicitTomorrow = true, explicitToday = false, nowMs = System.currentTimeMillis())
                            val triggerAtMs = (nextSlot as? ClockSlot.Upcoming)?.triggerAtMs ?: (System.currentTimeMillis() + 60_000L)
                            val forced = makeScheduledReminder(
                                triggerAtMs,
                                slotOutcome.task,
                                System.currentTimeMillis(),
                                slotOutcome.style,
                                slotOutcome.mode,
                                isRelative = false,
                                daily = slotOutcome.daily,
                                voiceOnly = slotOutcome.voiceOnly,
                            )
                            clearPendingReminder(context)
                            return scheduleAndConfirm(
                                context,
                                forced,
                                source,
                                corrUseMl,
                                rawTranscript = rawText,
                                normalizedText = matchText,
                                action = "update",
                                forceUpdateId = targetId,
                                normalizedTime = normHHmm,
                                periodHint = pEff,
                                oldTime = oldTimeStr,
                            )
                        }
                    } else if (lastCtx != null) {
                        saveLastReminderContext(context, -1, lastCtx.task, h24, corrClock.minute, pEff, lastCtx.daily, lastCtx.voiceOnly, lastCtx.mode)
                        val pMl = periodLabelMl(pEff)
                        val reply = if (corrUseMl) {
                            "സമയം ${if (pMl.isNotBlank()) "$pMl " else ""}${formatClock12(h24, corrClock.minute)} ആയി മാറ്റി."
                        } else {
                            "Updated time to ${formatClock12(h24, corrClock.minute)}."
                        }
                        val log = buildTurnDebugLog(context, source, rawText, intent = "reminder_time_updated", task = lastCtx.task, time = normHHmm, normalizedTime = normHHmm, action = "update", actionExecuted = false, oldTime = oldTimeStr, newTime = normHHmm)
                        ReminderDebugLog.append(context, log)
                        LocalActivityLog.append(context, "reminder_time_updated", log)
                        return dualResult("tool_reminder_clarify", reply, log, corrUseMl)
                    }
                }
            }
        }

        // 0d. EXPENSE DELETE LAST ("Last save cheythathu kalayu", "last chilavu delete cheyyu").
        if (ExpenseStore.isDeleteLastQuery(cleaned, matchText)) {
            val deleted = ExpenseStore.deleteLast(context)
            val todayTotal = ExpenseStore.formatAmount(ExpenseStore.totalForDate(context))
            val reply = if (deleted == null) {
                if (useMl) "ഡിലീറ്റ് ചെയ്യാൻ ചിലവുകൾ ഒന്നുമില്ല." else "No expenses to delete."
            } else {
                val amtStr = ExpenseStore.formatAmount(deleted.amount)
                if (useMl) "ഡിലീറ്റ് ചെയ്തു: ${deleted.itemCanonical}, $amtStr രൂപ. ഇന്നത്തെ ആകെ $todayTotal രൂപ."
                else "Deleted: ${deleted.itemCanonical}, $amtStr roopa. Innathe total $todayTotal roopa."
            }
            val log = "expense:delete_last id=${deleted?.id ?: "none"} item=${deleted?.itemCanonical ?: "none"} todayTotal=$todayTotal source=$source"
            return dualResult("tool_expense_delete_last", reply, log, useMl)
        }

        // 0d-00. ACCOUNT BALANCE (SET / ADD / QUERY) — MUST run BEFORE baakki/income/expense!
        // Does NOT create income/expense entries and does NOT alter baakki.
        val acctBalIntent = ExpenseStore.parseAccountBalanceIntent(rawText, matchText)
        if (acctBalIntent != null) {
            return when (acctBalIntent) {
                is ExpenseStore.AccountBalanceIntent.Set -> {
                    val res = ExpenseStore.setAccountBalance(context, acctBalIntent.amount, rawText)
                    val reply = ExpenseStore.spokenAccountBalanceSet(res, useMl)
                    val log = "account_balance:set new=${ExpenseStore.formatAmount(res.newBalance)} source=$source"
                    dualResult("tool_account_balance_set", reply, log, useMl)
                }
                is ExpenseStore.AccountBalanceIntent.Add -> {
                    val res = ExpenseStore.addAccountBalance(context, acctBalIntent.amount, rawText)
                    val reply = ExpenseStore.spokenAccountBalanceAdd(res, useMl)
                    val log = "account_balance:add first=${res.wasFirstTime} add=${ExpenseStore.formatAmount(res.amount)} new=${ExpenseStore.formatAmount(res.newBalance)} source=$source"
                    dualResult("tool_account_balance_add", reply, log, useMl)
                }
                is ExpenseStore.AccountBalanceIntent.Query -> {
                    val reply = ExpenseStore.spokenAccountBalanceQuery(context, useMl)
                    val log = "account_balance:query source=$source"
                    dualResult("tool_account_balance_query", reply, log, useMl)
                }
            }
        }

        // 0d-a. INCOME / VARUMAANAM QUERIES & SAVE (deterministic, separate from expense totals).
        if (ExpenseStore.isIncomeWeekQuery(cleaned, matchText)) {
            val reply = ExpenseStore.spokenIncomeWeek(context, useMl)
            val log = "route:tool_income_week source=$source"
            LocalActivityLog.append(context, "income_query", "transcript=\"$rawText\" intent=tool_income_week")
            return dualResult("tool_income_week", reply, log, useMl)
        }
        if (ExpenseStore.isIncomeTodayQuery(cleaned, matchText)) {
            val reply = ExpenseStore.spokenIncomeToday(context, useMl)
            val log = "route:tool_income_today source=$source"
            LocalActivityLog.append(context, "income_query", "transcript=\"$rawText\" intent=tool_income_today")
            return dualResult("tool_income_today", reply, log, useMl)
        }
        if (ExpenseStore.isBalanceQuery(cleaned, matchText)) {
            val reply = ExpenseStore.spokenBalanceToday(context, useMl)
            val log = "route:tool_balance_today source=$source"
            LocalActivityLog.append(context, "income_query", "transcript=\"$rawText\" intent=tool_balance_today")
            return dualResult("tool_balance_today", reply, log, useMl)
        }
        val parsedIncome = ExpenseStore.parseIncome(cleaned, matchText)
        if (parsedIncome != null) {
            val saved = ExpenseStore.addIncome(
                context = context,
                amount = parsedIncome.amount,
                sourceLabel = parsedIncome.sourceLabel,
                note = parsedIncome.note,
            )
            if (!ExpenseStore.verifyExists(context, saved.id)) {
                val errReply = if (useMl) "വരുമാനം ഡാറ്റാബേസിൽ സേവ് ആയില്ല. വീണ്ടും ശ്രമിക്കുക."
                else "Income was NOT saved in database. Please try again."
                return dualResult("tool_income_failed", errReply, "income:verify_failed id=${saved.id}", useMl)
            }
            val reply = ExpenseStore.spokenIncomeSaved(context, saved, useMl)
            val log = "income:saved id=${saved.id} source=${saved.itemOriginal} amount=${ExpenseStore.formatAmount(saved.amount)} source=$source"
            ReminderDebugLog.append(context, log)
            return dualResult("tool_income_add", reply, log, useMl)
        }

        // 0d-0. PROFIT QUERY ("Innathe profit ethra?", "Petrol kazhinju profit ethra?", "Petrol illathe profit?").
        if (ExpenseStore.isProfitQuery(cleaned, matchText)) {
            val excludePetrol = ExpenseStore.isExcludePetrolProfit(cleaned, matchText)
            val reply = ExpenseStore.spokenProfit(context, excludePetrol, useMl)
            val log = "route:tool_expense_profit excludePetrol=$excludePetrol source=$source"
            LocalActivityLog.append(context, "expense_query", "transcript=\"$rawText\" intent=tool_expense_profit excludePetrol=$excludePetrol")
            return dualResult("tool_expense_profit", reply, log, useMl)
        }

        // 0d-0b. ITEM-SPECIFIC QUERY ("Ethra cigarette", "Innu ethra cigarette valichu?", "Innu petrol ethra?", "Innale ethra cigarette?").
        val itemQuery = ExpenseStore.parseItemQuery(cleaned, matchText, context)
        if (itemQuery != null) {
            val reply = ExpenseStore.spokenItemQuery(context, itemQuery, useMl)
            val log = "route:tool_expense_item item=${itemQuery.canonical} range=${itemQuery.range.startDate}..${itemQuery.range.endDate} source=$source"
            LocalActivityLog.append(context, "expense_query", "transcript=\"$rawText\" intent=tool_expense_item $log")
            return dualResult("tool_expense_item", reply, log, useMl)
        }

        // 0d-1. EXPENSE TODAY LIST ("innathe list parayu").
        if (ExpenseStore.isTodayListQuery(cleaned, matchText)) {
            val reply = ExpenseStore.spokenTodayList(context, useMl)
            val log = "route:tool_expense_today_list source=$source"
            LocalActivityLog.append(context, "expense_query", "transcript=\"$rawText\" intent=tool_expense_today_list")
            return dualResult("tool_expense_today_list", reply, log, useMl)
        }

        // 0d-2. EXPENSE WEEK SUMMARY ("ee aazhcha chilavu ethra").
        if (ExpenseStore.isWeekQuery(cleaned, matchText)) {
            val reply = ExpenseStore.spokenWeekSummary(context, useMl)
            val log = "route:tool_expense_week source=$source"
            LocalActivityLog.append(context, "expense_query", "transcript=\"$rawText\" intent=tool_expense_week")
            return dualResult("tool_expense_week", reply, log, useMl)
        }

        // 0d-3. EXPENSE TODAY TOTAL ("Total expense", "Innathe total expense ethra?", "innathe chilavu ethra").
        if (ExpenseStore.isTodayQuery(cleaned, matchText)) {
            val reply = ExpenseStore.spokenTodaySummary(context, useMl)
            val log = "route:tool_expense_today source=$source"
            LocalActivityLog.append(context, "expense_query", "transcript=\"$rawText\" intent=tool_expense_today")
            return dualResult("tool_expense_today", reply, log, useMl)
        }

        // 0d-4. EXPENSE MONTHLY SUMMARY ("Ee maasam ethra chilavaayi", "this month expenses").
        if (ExpenseStore.isMonthlyQuery(cleaned)) {
            val reply = ExpenseStore.spokenMonthlySummary(context, useMl)
            val log = "route:tool_expense_summary source=$source"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "expense_query", "transcript=\"$rawText\" intent=tool_expense_summary")
            return dualResult("tool_expense_summary", reply, log, useMl)
        }

        // 0d-5. REPEAT LAST ITEM ("Oru chaya koodi", "ഒരു ചായ കൂടി").
        val repeatReq = ExpenseStore.parseRepeatItem(cleaned)
        if (repeatReq != null) {
            val unitPrice = ExpenseStore.lastUnitPriceForItem(context, repeatReq.canonical)
            val totalPrice = Math.round((unitPrice * repeatReq.qty) * 100.0) / 100.0
            val cat = ExpenseStore.detectCategory(repeatReq.canonical)
            val parsed = listOf(
                ExpenseStore.ParsedExpense(
                    amount = totalPrice,
                    category = cat,
                    note = repeatReq.canonical,
                    itemCanonical = repeatReq.canonical,
                    itemOriginal = repeatReq.canonical,
                    qty = if (repeatReq.canonical == "petrol") null else repeatReq.qty,
                    unit = "",
                )
            )
            val batch = ExpenseStore.saveBatchWithDedup(context, cleaned, parsed)
            if (batch.deduplicated) {
                val reply = if (useMl) "ഇത് നേരത്തെ സേവ് ചെയ്തിട്ടുണ്ട്." else "Already saved just now."
                return dualResult("tool_expense_dedup", reply, "expense:dedup_skip source=$source", useMl)
            }
            val reply = ExpenseStore.spokenSaveSummary(context, batch.saved, useMl)
            val log = "expense:repeat item=${repeatReq.canonical} qty=${repeatReq.qty} amount=${ExpenseStore.formatAmount(totalPrice)} id=${batch.saved.firstOrNull()?.id}"
            ReminderDebugLog.append(context, log)
            return dualResult("tool_expense_add", reply, log, useMl)
        }

        // 0e. EXPENSE SAVE (single or multi-item, petrol w/ or w/o litres, no carryover, sanity guard qty > 20, 10s dedup).
        // Rule 1 safety net: correction words NEVER create a new entry.
        val parsedExpenses = if (ExpenseStore.hasCorrectionWord(cleaned)) emptyList() else ExpenseStore.parseExpenses(cleaned, context)
        if (parsedExpenses.isNotEmpty()) {
            // Rule 7: Sanity guard for qty > 20 on food/drink/smoke items -> ask confirm, DO NOT save.
            val flagged = ExpenseStore.findSanityGuardViolation(parsedExpenses)
            if (flagged != null) {
                ExpenseStore.savePendingConfirm(context, cleaned, parsedExpenses, flagged)
                val qStr = ExpenseStore.formatAmount(flagged.qty ?: 0.0)
                val aStr = ExpenseStore.formatAmount(flagged.amount)
                val reply = if (useMl) {
                    "കൺഫേം ചെയ്യാമോ? ${flagged.itemCanonical} $qStr എണ്ണം, $aStr രൂപ സേവ് ചെയ്യണോ?"
                } else {
                    "Confirm cheyyamo? ${flagged.itemCanonical} $qStr ennam, $aStr roopa save cheyyano?"
                }
                val log = "expense:sanity_guard_confirm item=${flagged.itemCanonical} qty=$qStr amount=$aStr source=$source"
                ReminderDebugLog.append(context, log)
                return dualResult("tool_expense_confirm", reply, log, useMl)
            }
            val batch = ExpenseStore.saveBatchWithDedup(context, cleaned, parsedExpenses)
            if (batch.deduplicated) {
                val reply = if (useMl) "ഇത് നേരത്തെ സേവ് ചെയ്തിട്ടുണ്ട്." else "Already saved just now."
                return dualResult("tool_expense_dedup", reply, "expense:dedup_skip source=$source", useMl)
            }
            val missing = batch.saved.firstOrNull { !ExpenseStore.verifyExists(context, it.id) }
            if (missing != null) {
                val errReply = if (useMl) "ചിലവ് ഡാറ്റാബേസിൽ സേവ് ആയില്ല. ദയവായി വീണ്ടും ശ്രമിക്കുക."
                else "Expense was NOT saved in database. Please try again."
                return dualResult("tool_expense_failed", errReply, "expense:verify_failed id=${missing.id}", useMl)
            }
            val todayTotal = ExpenseStore.formatAmount(ExpenseStore.totalForDate(context))
            val reply = ExpenseStore.spokenSaveSummary(context, batch.saved, useMl)
            val log = "expense:saved_batch count=${batch.saved.size} items=[${batch.saved.joinToString(",") { "${it.itemCanonical}:${ExpenseStore.formatAmount(it.amount)}" }}] todayTotal=$todayTotal source=$source"
            ReminderDebugLog.append(context, log)
            return dualResult("tool_expense_add", reply, log, useMl)
        }

        // 0e-1. BARE EXPENSE ("800 koduthu", "800 chilavaayi") -> save as expense, NOT income.
        val bareExpense = if (ExpenseStore.hasCorrectionWord(cleaned)) null else ExpenseStore.parseBareExpense(cleaned, matchText)
        if (bareExpense != null) {
            val batch = ExpenseStore.saveBatchWithDedup(context, cleaned, listOf(bareExpense))
            if (batch.deduplicated) {
                val reply = if (useMl) "ഇത് നേരത്തെ സേവ് ചെയ്തിട്ടുണ്ട്." else "Already saved just now."
                return dualResult("tool_expense_dedup", reply, "expense:dedup_skip source=$source", useMl)
            }
            val reply = ExpenseStore.spokenSaveSummary(context, batch.saved, useMl)
            val log = "expense:saved_bare id=${batch.saved.firstOrNull()?.id} amount=${ExpenseStore.formatAmount(bareExpense.amount)} source=$source"
            ReminderDebugLog.append(context, log)
            return dualResult("tool_expense_add", reply, log, useMl)
        }

        // 0e-2. AMBIGUOUS AMOUNT with no verb/item ("800", "500 roopa") -> ask, save nothing!
        if (ExpenseStore.isAmbiguousAmount(cleaned, matchText)) {
            val reply = if (useMl) "കിട്ടിയതാണോ, ചിലവായതാണോ?" else "Kittiyathano, chilavaayathano?"
            val log = "expense:ambiguous_amount transcript=\"$rawText\" source=$source"
            LocalActivityLog.append(context, "expense_ambiguous", log)
            return dualResult("tool_money_ambiguous", reply, log, useMl)
        }

        // 0f. Follow-up confirmation ("ആ ചെയ്", "set cheythu", "yes", "athe", "naale").
        // Order: pending timer replace -> pending past-time clarification -> prevUserText alarm request.
        if (YES_TOMORROW_CONFIRM_RE.matches(cleaned)) {
            val pendingTimer = TimerStore.consumePendingReplace(context)
            if (pendingTimer != null) {
                val (created, err) = TimerStore.schedule(context, pendingTimer.durationSec, pendingTimer.label)
                if (created == null) {
                    val reply = if (useMl) "ടൈമർ മാറ്റാൻ കഴിഞ്ഞില്ല ($err)." else "Failed to replace timer ($err)."
                    return dualResult("tool_timer_failed", reply, "timer:replace_failed err=$err", useMl)
                }
                val durTxt = if (useMl) TimerStore.formatDurationMl(created.durationSec) else TimerStore.formatDurationEn(created.durationSec)
                val reply = if (useMl) "സെറ്റ് ചെയ്തു: പഴയ ടൈമർ മാറ്റി $durTxt ടൈമർ." else "Set: replaced with a $durTxt timer."
                val log = "timer:replaced id=${created.id} dur=${created.durationSec}s action_executed=true"
                LocalActivityLog.append(context, "timer_replaced", "transcript=\"$rawText\" intent=tool_timer_set $log")
                return dualResult("tool_timer_set", reply, log, useMl)
            }
            val clarified = consumePendingClarify(context)
            if (clarified != null) {
                clearPendingReminder(context)
                return scheduleAndConfirm(context, clarified, source, useMl || MALAYALAM_SCRIPT.containsMatchIn(clarified.task), rawTranscript = rawText, normalizedText = matchText, action = "execute_pending")
            }
            if (!prevUserText.isNullOrBlank()) {
                val prevClean = stripWakeFiller(normalize(prevUserText))
                val prevNorm = malayalamToManglishForMatch(prevClean)
                val prevOutcome = parseAlarmOrReminder(prevClean, System.currentTimeMillis(), lastCtx)
                when (prevOutcome) {
                    is AlarmParseOutcome.Scheduled -> {
                        return scheduleAndConfirm(context, prevOutcome.reminder, source, useMl || isMalayalamPreferred(prevClean), rawTranscript = "$prevUserText -> $rawText", normalizedText = prevNorm, action = "execute_pending")
                    }
                    is AlarmParseOutcome.PastTime -> {
                        val nowMs = System.currentTimeMillis()
                        val slot = computeClockSlot(prevOutcome.hour24, prevOutcome.minute, if (prevOutcome.hour24 < 12) "am" else "pm", explicitTomorrow = true, explicitToday = false, nowMs = nowMs)
                        val triggerAt = (slot as? ClockSlot.Upcoming)?.triggerAtMs
                        if (triggerAt != null) {
                            val r = makeScheduledReminder(triggerAt, prevOutcome.task, nowMs, prevOutcome.style, prevOutcome.mode, isRelative = false, daily = prevOutcome.daily, voiceOnly = prevOutcome.voiceOnly)
                            return scheduleAndConfirm(context, r, source, useMl || prevOutcome.useMl, rawTranscript = "$prevUserText -> $rawText", normalizedText = prevNorm, action = "execute_pending")
                        }
                    }
                    else -> {}
                }
            }
        }

        // 1. CREATE FIRST: "ormmippikku / അലാറം വയ്ക്കുക / remind cheyyanam / parayanam / 10 minute kazhinju vilikku" + time (or "ആ സമയത്ത്").
        val outcome = parseAlarmOrReminder(cleaned, System.currentTimeMillis(), lastCtx)
        if (outcome != null && outcome !is AlarmParseOutcome.MissingTime) {
            return when (outcome) {
                is AlarmParseOutcome.PastTime -> {
                    savePendingClarify(context, outcome)
                    saveLastReminderContext(
                        context,
                        id = lastCtx?.id ?: -1,
                        task = outcome.task,
                        hour24 = outcome.hour24,
                        minute = outcome.minute,
                        period = if (outcome.hour24 >= 19) "night" else if (outcome.hour24 >= 12) "pm" else "am",
                        daily = outcome.daily,
                        voiceOnly = outcome.voiceOnly,
                        mode = outcome.mode,
                    )
                    val log = buildTurnDebugLog(
                        context, source, rawText, intent = "tool_alarm_past",
                        task = outcome.task, normalizedTime = formatHHmm(outcome.hour24, outcome.minute),
                        action = "fill_slot", scheduled = false,
                    )
                    ReminderDebugLog.append(context, log)
                    LocalActivityLog.append(context, "alarm_past_time", log)
                    Log.i(TAG, "route:tool_alarm_past $log")
                    dualResult("tool_alarm_past", outcome.reply, log, outcome.useMl)
                }
                is AlarmParseOutcome.Scheduled -> {
                    clearPendingClarify(context)
                    clearPendingReminder(context)
                    val cal = localCal(outcome.reminder.triggerAtMs)
                    val normHHmm = formatHHmm(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
                    scheduleAndConfirm(
                        context, outcome.reminder, source, useMl,
                        rawTranscript = rawText, normalizedText = matchText,
                        action = "create", normalizedTime = normHHmm,
                        periodHint = detectDayPeriod(matchText) ?: detectDayPeriod(cleaned) ?: lastCtx?.period,
                    )
                }
                is AlarmParseOutcome.MissingTask -> {
                    val pEff = outcome.period
                    val h24 = resolveHour24(outcome.hour24, pEff) ?: outcome.hour24
                    val normHHmm = formatHHmm(h24, outcome.minute)
                    savePendingReminder(
                        context,
                        PendingReminderState(
                            ts = System.currentTimeMillis(),
                            task = "",
                            daily = outcome.daily,
                            voiceOnly = outcome.voiceOnly,
                            mode = outcome.mode,
                            period = pEff,
                            hour24 = h24,
                            minute = outcome.minute,
                            awaiting = "task",
                            style = outcome.style,
                        ),
                    )
                    saveLastReminderContext(context, id = -1, task = lastCtx?.task.orEmpty(), hour24 = h24, minute = outcome.minute, period = pEff, daily = outcome.daily, voiceOnly = outcome.voiceOnly, mode = outcome.mode)
                    val pMl = periodLabelMl(pEff)
                    val ask = if (outcome.useMl) {
                        "${if (outcome.daily) "ദിവസവും " else ""}${if (pMl.isNotBlank()) "$pMl " else ""}${formatClock12(h24, outcome.minute)}-ന് എന്താണ് ഓർമ്മിപ്പിക്കേണ്ടത്?"
                    } else {
                        "What should I remind you about at ${formatClock12(h24, outcome.minute)}?"
                    }
                    val log = buildTurnDebugLog(context, source, rawText, intent = "reminder_missing_task", normalizedTime = normHHmm, action = "fill_slot", scheduled = false)
                    ReminderDebugLog.append(context, log)
                    LocalActivityLog.append(context, "reminder_missing_task", log)
                    Log.i(TAG, "route:tool_reminder_clarify $log")
                    dualResult("tool_reminder_clarify", ask, log, outcome.useMl)
                }
                is AlarmParseOutcome.MissingTime -> error("handled below")
            }
        }

        // 2. CANCEL SECOND: ONLY when user cancels the reminder itself ("reminder venda / cancel cheyyu / ozhivakku") with NO new time/create verb.
        val hasCreateSignal = (STRONG_CREATE_VERB_RE.containsMatchIn(cleaned) || STRONG_CREATE_VERB_RE.containsMatchIn(matchText)) &&
            (HAS_TIME_EXPR_RE.containsMatchIn(normalizeMalayalamTimeForms(cleaned)) || HAS_TIME_EXPR_RE.containsMatchIn(matchText))
        if (!hasCreateSignal) {
            val cancelMatch = parseCancelReminder(cleaned, matchText)
            if (cancelMatch != null) {
                return cancelReminder(context, cancelMatch.query, cancelMatch.cancelAll, useMl, source)
            }
        }

        // 3. LIST THIRD (today's reminders or all pending reminders).
        if (isTodayRemindersQuery(matchText, cleaned)) {
            return listTodayReminders(context, useMl, source)
        }
        if (isReminderListQuery(matchText, cleaned)) {
            return listReminders(context, useMl, source)
        }

        if (outcome is AlarmParseOutcome.MissingTime) {
            savePendingReminder(
                context,
                PendingReminderState(
                    ts = System.currentTimeMillis(),
                    task = outcome.task,
                    daily = outcome.daily,
                    voiceOnly = outcome.voiceOnly,
                    mode = outcome.mode,
                    period = outcome.period,
                    hour24 = null,
                    minute = null,
                    awaiting = "time",
                    style = outcome.style,
                ),
            )
            saveLastReminderContext(
                context,
                id = -1,
                task = outcome.task,
                hour24 = lastCtx?.hour24,
                minute = lastCtx?.minute,
                period = outcome.period ?: lastCtx?.period,
                daily = outcome.daily,
                voiceOnly = outcome.voiceOnly,
                mode = outcome.mode,
            )
            val pMl = periodLabelMl(outcome.period)
            val ask = if (outcome.useMl) {
                val dailyPart = if (outcome.daily) "ദിവസവും " else ""
                val periodPart = if (pMl.isNotBlank()) "$pMl " else ""
                if (outcome.task.isNotBlank()) {
                    "$dailyPart$periodPart'${outcome.task}' ഓർമ്മിപ്പിക്കേണ്ട സമയം ഏതാണ്?"
                } else {
                    "${dailyPart}${periodPart}ഏത് സമയത്താണ് ഓർമ്മിപ്പിക്കേണ്ടത്?"
                }
            } else {
                if (outcome.task.isNotBlank()) "What time should I remind you to ${outcome.task}?" else "What time should I set the reminder for?"
            }
            val log = buildTurnDebugLog(context, source, rawText, intent = "reminder_missing_time", task = outcome.task, action = "fill_slot", scheduled = false)
            ReminderDebugLog.append(context, log)
            LocalActivityLog.append(context, "reminder_missing_time", log)
            Log.i(TAG, "route:tool_reminder_clarify $log")
            return dualResult("tool_reminder_clarify", ask, log, outcome.useMl)
        }

        if (REMINDER_INTENT_RE.containsMatchIn(cleaned) || REMINDER_INTENT_RE.containsMatchIn(matchText)) {
            val log = buildTurnDebugLog(context, source = source, rawText = rawText, intent = "reminder_parse_failed", action = "fill_slot", scheduled = false)
            ReminderDebugLog.append(context, log)
            LocalActivityLog.append(context, "reminder_parse_failed", log)
            Log.w(TAG, "route:tool_reminder_clarify $log")
            val ask = if (useMl) {
                "ഏത് സമയത്താണ് ഓർമ്മിപ്പിക്കേണ്ടതെന്ന് മനസ്സിലായില്ല. ഉദാഹരണത്തിന്: \"രാത്രി 9:50ന് വീട്ടിലേക്ക് വിളിക്കാൻ ഓർമ്മിപ്പിക്കണം\"."
            } else {
                "I didn't catch the reminder time. Try: remind me at 9:50 PM to call home."
            }
            return dualResult("tool_reminder_clarify", ask, log, useMl)
        }

        // 4. Time tool.
        if (isTimeQuery(lower, cleaned)) {
            val reply = formatCurrentTime(System.currentTimeMillis(), useMl)
            val log = "route:tool_time source=$source"
            Log.i(TAG, "$log reply=\"$reply\"")
            return dualResult("tool_time", reply, log, useMl)
        }

        // 5. Date / day tool.
        if (isDateQuery(lower, cleaned)) {
            val tomorrow = lower.contains("tomorrow") || lower.contains("naale") || cleaned.contains("നാളെ")
            val reply = formatDate(System.currentTimeMillis(), useMl, tomorrow)
            val log = "route:tool_date source=$source"
            Log.i(TAG, "$log reply=\"$reply\"")
            return dualResult("tool_date", reply, log, useMl)
        }

        // 6. Battery tool.
        if (isBatteryQuery(lower, cleaned)) {
            val reply = formatBattery(context, useMl)
            val log = "route:tool_battery source=$source"
            Log.i(TAG, "$log reply=\"$reply\"")
            return dualResult("tool_battery", reply, log, useMl)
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
            Regex("\\b(uchakku|afternoon|noon|vaikunneram|vaikittu|vaikitt|evening|pm|p\\.m\\.)\\b|ഉച്ചയ്ക്ക്|വൈകുന്നേരം|വൈകിട്ട്").containsMatchIn(lower) -> "pm"
            Regex("\\b(rathri|night)\\b|രാത്രി").containsMatchIn(lower) -> "night"
            else -> null
        }
    }

    private fun resolveHour24(hourInput: Int, periodHint: String?): Int? {
        if (hourInput !in 0..23) return null
        return when (periodHint) {
            "am" -> if (hourInput in 1..12) (if (hourInput == 12) 0 else hourInput) else hourInput
            "pm" -> if (hourInput in 1..12) (if (hourInput == 12) 12 else hourInput + 12) else hourInput
            "night" -> if (hourInput in 1..12) {
                when {
                    hourInput == 12 -> 0
                    hourInput in 7..11 -> hourInput + 12
                    else -> hourInput // rathri 1..6 = late night AM
                }
            } else hourInput
            else -> hourInput
        }
    }

    private fun localCal(ms: Long): Calendar =
        Calendar.getInstance(java.util.TimeZone.getDefault()).apply { timeInMillis = ms }

    private fun formatDateLabel(ms: Long, nowMs: Long, useMl: Boolean): String {
        val now = localCal(nowMs)
        val at = localCal(ms)
        val dFmt = SimpleDateFormat("dd MMM", Locale.US)
        val dateStr = dFmt.format(Date(ms))
        val dayDiff = at.get(Calendar.DAY_OF_YEAR) - now.get(Calendar.DAY_OF_YEAR) +
            (at.get(Calendar.YEAR) - now.get(Calendar.YEAR)) * 365
        return when (dayDiff) {
            0 -> if (useMl) "ഇന്ന് ($dateStr)" else "today ($dateStr)"
            1 -> if (useMl) "നാളെ ($dateStr)" else "tomorrow ($dateStr)"
            else -> dateStr
        }
    }

    private sealed class ClockSlot {
        data class Upcoming(val triggerAtMs: Long, val cal: Calendar) : ClockSlot()
        data class AlreadyPassed(val hour24: Int, val minute: Int, val todayCal: Calendar, val tomorrowCal: Calendar) : ClockSlot()
    }

    private fun computeClockSlot(
        hourInput: Int,
        minute: Int,
        periodHint: String?,
        explicitTomorrow: Boolean,
        explicitToday: Boolean,
        nowMs: Long,
    ): ClockSlot? {
        if (minute !in 0..59 || hourInput !in 0..23) return null
        val now = localCal(nowMs)
        val tz = java.util.TimeZone.getDefault()
        val hasExplicitPeriod = periodHint != null
        val hour24 = resolveHour24(hourInput, periodHint) ?: return null

        val candidate = Calendar.getInstance(tz).apply {
            timeInMillis = nowMs
            if (explicitTomorrow) add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, hour24)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }

        if (explicitTomorrow) {
            return ClockSlot.Upcoming(candidate.timeInMillis, candidate)
        }

        // Future today -> valid immediately!
        if (candidate.timeInMillis > now.timeInMillis + 5_000L) {
            return ClockSlot.Upcoming(candidate.timeInMillis, candidate)
        }

        // Explicit "today"/"innu" or explicit AM/PM/period that already passed today -> NEVER silently accept!
        if (explicitToday || hasExplicitPeriod) {
            val tomorrowCal = (candidate.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) }
            return ClockSlot.AlreadyPassed(hour24, minute, candidate, tomorrowCal)
        }

        // Bare 1..12 time (e.g. "4:17" when current time is 4:19 PM or 4:19 AM):
        // Check the same half-day slot first! If it passed within the last 3 hours, refuse silently rolling to +12h.
        if (hourInput in 1..12) {
            val altHour24 = (hour24 + 12) % 24
            val altCandidate = Calendar.getInstance(tz).apply {
                timeInMillis = nowMs
                set(Calendar.HOUR_OF_DAY, altHour24)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val nowIsPm = now.get(Calendar.HOUR_OF_DAY) >= 12
            val sameHalfDay = if (nowIsPm && hourInput != 12) altCandidate else if (nowIsPm && hourInput == 12) altCandidate else candidate
            val pastDeltaMs = now.timeInMillis - sameHalfDay.timeInMillis
            if (pastDeltaMs in 0L..(3L * 3600L * 1000L)) {
                val nextDay = (sameHalfDay.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) }
                return ClockSlot.AlreadyPassed(sameHalfDay.get(Calendar.HOUR_OF_DAY), minute, sameHalfDay, nextDay)
            }
            // Otherwise if the alternate AM/PM slot is still ahead today, pick it cleanly (e.g. "4 manikku" at 10 AM -> 4 PM today).
            if (altCandidate.timeInMillis > now.timeInMillis + 5_000L) {
                return ClockSlot.Upcoming(altCandidate.timeInMillis, altCandidate)
            }
        }

        // 24-hour time or both AM/PM passed today -> report past time and ask about tomorrow with exact date.
        val tomorrowCal = (candidate.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) }
        return ClockSlot.AlreadyPassed(hour24, minute, candidate, tomorrowCal)
    }

    private fun cleanTask(task: String, isWake: Boolean = false): String {
        var out = task
            .replace(Regex(",.*$"), "")
            .replace(Regex("/.*$"), "")
            .replace(CORRECTION_PREFIX_RE, " ")
            .replace(ALARM_NEGATION_RE, " ")
            .replace(DAILY_RE, " ")
            .replace(SAME_TIME_REF_RE, " ")
        if (isWake) {
            out = out.replace(PERSISTENT_WAKE_NOISE_RE, " ")
        }
        return out
            .replace(Regex("\\b(?:night|morning|evening|afternoon|noon|today|tomorrow|innu|naale|ravile|uchakku|vaikunneram|vaikittu|rathri|nee|voice|lude|nu|nnu|at|for|on|in|reply|vare|kond\\w*)\\b|രാത്രി|രാവിലെ|ഉച്ചയ്ക്ക്|വൈകുന്നേരം|വൈകിട്ട്|ഇന്ന്|നാളെ|വിളിച്ചു\\s*കൊണ്ടിരിക്ക\\S*|വിളിച്ചുകൊണ്ടിരിക്ക\\S*|വിളിച്ചോണ്ടിരിക്ക\\S*", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("^(?:to|about|that|for|enne|എന്നെ|ക്ക്|ക്കു|ിന്|ിനു|ന്|നു)\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*$REMINDER_VERB_PATTERN\\s*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*(?:ennu|enn|എന്ന്|എന്നു)\\s*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*(?:set\\s*cheyy\\w*|cheyy\\w*|please|plz|pls|alarm|alarms|set|അലാറം|അലാം|വയ്ക്കുക|വെക്കുക|വെയ്ക്കുക|വയ്ക്കണം|വെക്കണം|വയ്ക്കൂ|വെക്കൂ|വച്ചോ|വെച്ചോ|സെറ്റ്\\s*ചെയ്യുക|സെറ്റ്\\s*ചെയ്യൂ|സെറ്റ്\\s*ചെയ്യ്|സെറ്റ്|ക്ക്|ക്കു|ിന്|ിനു|ന്|നു)\\s*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*(?:ennu|enn|എന്ന്|എന്നു)\\s*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^[\\s,.!?;:…—–।/-]+|[\\s,.!?;:…—–।/-]+$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun formatConfirmClock(ms: Long): String {
        val cal = localCal(ms)
        val h24 = cal.get(Calendar.HOUR_OF_DAY)
        val m = cal.get(Calendar.MINUTE)
        val h12 = if (h24 % 12 == 0) 12 else h24 % 12
        return "$h12:${"%02d".format(m)} ${if (h24 < 12) "AM" else "PM"}"
    }

    private fun dayPeriodMl(ms: Long): String {
        val h24 = localCal(ms).get(Calendar.HOUR_OF_DAY)
        return when (h24) {
            in 4..11 -> "രാവിലെ"
            in 12..15 -> "ഉച്ചയ്ക്ക്"
            in 16..18 -> "വൈകുന്നേരം"
            else -> "രാത്രി"
        }
    }

    private fun formatConfirmDateTime(ms: Long, nowMs: Long, useMl: Boolean): String {
        val label = formatDateLabel(ms, nowMs, useMl)
        val clock = formatConfirmClock(ms)
        return "$label, $clock"
    }

    private fun detectMode(fullText: String, taskRaw: String, voiceOnly: Boolean): String {
        // Negation scope: "alarm venda" / "no alarm" / "voice lude" -> ALWAYS voice-only reminder (NO alarm ring, NO snooze screen).
        if (voiceOnly) return MODE_REMINDER
        // Persistent wake-up phrases ("വിളിച്ചു കൊണ്ടിരിക്കണം", "reply tharunnathu vare vilikku",
        // "ഞാൻ എഴുന്നേൽക്കുന്നത് വരെ", "ഉറങ്ങാൻ പോവാതെ വിളിക്കണം") -> ALWAYS full-screen Wake-up Alarm, never phone call.
        if (PERSISTENT_WAKE_ALARM_RE.containsMatchIn(fullText)) return MODE_WAKEUP
        // Explicit wake-up / alarm / "enne vilikkanam" -> Wake-up Talk Mode by default.
        if (WAKEUP_MODE_RE.containsMatchIn(fullText)) return MODE_WAKEUP
        // Calling someone else (e.g. "അമ്മയെ വിളിക്കാൻ ഓർമ്മിപ്പിക്കണം") stays a voice-only Smart Reminder.
        if (Regex("\\b(?:ormm?ippik\\w*|ormm?ipik\\w*|remind|parayanam|paranjaal\\s*mathi)\\b|ഓർമ്മിപ്പ|ഓർമിപ്പ|പറയണം", RegexOption.IGNORE_CASE).containsMatchIn(fullText)) {
            return MODE_REMINDER
        }
        if (Regex("\\b(?:vilikkan\\w*|vilikkane)\\b|വിളിക്കണ|വിളിച്ച്", RegexOption.IGNORE_CASE).containsMatchIn(fullText) &&
            (taskRaw.contains("enne", ignoreCase = true) || fullText.contains("എന്നെ"))
        ) {
            return MODE_WAKEUP
        }
        return MODE_REMINDER
    }

    private fun makeScheduledReminder(
        triggerAtMs: Long,
        task: String,
        nowMs: Long,
        style: String,
        mode: String,
        isRelative: Boolean,
        spanText: String = "",
        daily: Boolean = false,
        voiceOnly: Boolean = false,
    ): ParsedReminder {
        val useMl = style != "en"
        val dateTime = formatConfirmDateTime(triggerAtMs, nowMs, useMl)
        val clock = formatConfirmClock(triggerAtMs)
        val periodMl = dayPeriodMl(triggerAtMs)
        val isWake = mode == MODE_WAKEUP
        val dailyLabel = if (daily) (if (useMl) "ദിവസവും " else "daily ") else ""
        val isToday = localCal(triggerAtMs).get(Calendar.DAY_OF_YEAR) == localCal(nowMs).get(Calendar.DAY_OF_YEAR) &&
            localCal(triggerAtMs).get(Calendar.YEAR) == localCal(nowMs).get(Calendar.YEAR)
        // Strict past-tense confirmations ONLY (called/returned strictly after DB save + verification).
        val confirm = when {
            useMl && isWake && daily -> "സെറ്റ് ചെയ്തു: ദിവസവും $periodMl $clock, Wake-up അലാം ($task)."
            useMl && isWake && isRelative -> "സെറ്റ് ചെയ്തു: $spanText കഴിഞ്ഞ് $dateTime, Wake-up അലാം ($task)."
            useMl && isWake -> "സെറ്റ് ചെയ്തു: $dateTime, Wake-up അലാം ($task)."
            useMl && daily -> "സെറ്റ് ചെയ്തു: ദിവസവും $periodMl $clock, $task"
            useMl && isRelative -> "സെറ്റ് ചെയ്തു: $spanText കഴിഞ്ഞ് ($clock), $task"
            useMl && isToday -> "സെറ്റ് ചെയ്തു: ഇന്ന് $clock, $task"
            useMl -> "സെറ്റ് ചെയ്തു: $dateTime, $task"
            isWake -> "Set alarm ${dailyLabel}for $dateTime ($task)."
            daily -> "Set daily reminder for $clock: $task"
            else -> "Set reminder for $dateTime: $task"
        }
        val speech = if (isWake) {
            task
        } else if (useMl) {
            "ഓർമ്മിപ്പിക്കൽ: $task"
        } else {
            "Reminder: $task"
        }
        return ParsedReminder(
            triggerAtMs = triggerAtMs,
            task = task,
            speechText = speech,
            confirmReply = confirm,
            isRelative = isRelative,
            mode = mode,
            daily = daily,
            voiceOnly = voiceOnly || !isWake,
        )
    }

    private fun buildClockOutcome(
        fullText: String,
        hourRaw: Int,
        minute: Int,
        taskRaw: String,
        periodHint: String?,
        explicitTomorrow: Boolean,
        explicitToday: Boolean,
        nowMs: Long,
        style: String,
        mode: String,
        daily: Boolean = false,
        voiceOnly: Boolean = false,
    ): AlarmParseOutcome? {
        val isWake = mode == MODE_WAKEUP
        val defaultTask = if (isWake) (if (style == "en") "Wake up" else "എഴുന്നേൽക്കാൻ") else (if (style == "en") "check your reminder" else "ഓർമ്മിപ്പിക്കൽ")
        val cleanedTask = cleanTask(taskRaw, isWake = isWake)
        val task = if (cleanedTask.length < 2 || cleanedTask.equals("enne", true) || cleanedTask == "എന്നെ" || cleanedTask == "വിളിച്ച്" || cleanedTask == "വിളിക്കാൻ") defaultTask else cleanedTask
        val slot = computeClockSlot(hourRaw, minute, periodHint, explicitTomorrow, explicitToday, nowMs) ?: return null
        return when (slot) {
            is ClockSlot.Upcoming -> {
                AlarmParseOutcome.Scheduled(
                    makeScheduledReminder(slot.triggerAtMs, task, nowMs, style, mode, isRelative = false, daily = daily, voiceOnly = voiceOnly)
                )
            }
            is ClockSlot.AlreadyPassed -> {
                // Daily recurring reminders automatically start tomorrow at the same local time.
                if (daily) {
                    return AlarmParseOutcome.Scheduled(
                        makeScheduledReminder(slot.tomorrowCal.timeInMillis, task, nowMs, style, mode, isRelative = false, daily = true, voiceOnly = voiceOnly)
                    )
                }
                val useMl = style != "en"
                val passedClock = formatConfirmClock(slot.todayCal.timeInMillis)
                val nowClock = formatConfirmClock(nowMs)
                val tomorrowDate = SimpleDateFormat("dd MMM", Locale.US).format(slot.tomorrowCal.time)
                val reply = if (useMl) {
                    "$passedClock ഇന്ന് കഴിഞ്ഞുപോയി (ഇപ്പോൾ $nowClock ആണ്). നാളെ ($tomorrowDate) $passedClock-ന് set ചെയ്യട്ടെ, അതോ വേറെ സമയം പറയണോ?"
                } else {
                    "$passedClock has already passed today (it's $nowClock now). Should I set it for tomorrow ($tomorrowDate) at $passedClock, or a different time?"
                }
                val log = "alarm:past_time requested=$passedClock now=$nowClock tomorrow=$tomorrowDate mode=$mode"
                AlarmParseOutcome.PastTime(reply, log, slot.hour24, slot.minute, task, mode, useMl, style, daily = daily, voiceOnly = voiceOnly)
            }
        }
    }

    private fun buildRelativeOutcome(
        seconds: Long,
        taskRaw: String,
        nowMs: Long,
        style: String,
        mode: String,
        daily: Boolean = false,
        voiceOnly: Boolean = false,
    ): AlarmParseOutcome? {
        if (seconds < 1L || seconds > 7L * 24L * 3600L) return null
        val defaultTask = if (mode == MODE_WAKEUP) (if (style == "en") "Wake up" else "എഴുന്നേൽക്കുക") else (if (style == "en") "check your reminder" else "ഓർമ്മിപ്പിക്കൽ")
        val cleanedTask = cleanTask(taskRaw)
        val task = if (cleanedTask.length < 2 || cleanedTask.equals("enne", true)) defaultTask else cleanedTask
        val triggerAtMs = nowMs + seconds * 1_000L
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
        return AlarmParseOutcome.Scheduled(
            makeScheduledReminder(triggerAtMs, task, nowMs, style, mode, isRelative = true, spanText = spanText, daily = daily, voiceOnly = voiceOnly)
        )
    }

    /** Back-compat wrapper returning only Upcoming reminders. */
    fun parseReminder(rawText: String, nowMs: Long = System.currentTimeMillis()): ParsedReminder? =
        (parseAlarmOrReminder(rawText, nowMs) as? AlarmParseOutcome.Scheduled)?.reminder

    /**
     * Parses Malayalam, Manglish, and English alarm, wake-up talk alarm, and voice-only/daily reminder commands.
     * Supports multi-sentence inputs like:
     *   "Daily night 9.50pm nu Veettilekk vilikkan ormippikkanam. Alarm venda, nee voice lude paranjaal mathi"
     *   "Ravile 7 nu enne vilikkanam, njan reply tharunnathu vare enthenkilum okke paranjukondirikkanam"
     *   "9 mani 50 nu medicine kazhikkan ormippikkanam"
     *   "onpathu ara nu call cheyyan parayanam"
     */
    private fun formatHHmm(hour24: Int, minute: Int): String =
        String.format(Locale.US, "%02d:%02d", hour24.coerceIn(0, 23), minute.coerceIn(0, 59))

    private fun formatClock12(hour24: Int, minute: Int): String {
        val h12 = if (hour24 % 12 == 0) 12 else hour24 % 12
        return "$h12:${"%02d".format(minute)} ${if (hour24 < 12) "AM" else "PM"}"
    }

    private fun periodLabelMl(period: String?): String = when (period) {
        "am" -> "രാവിലെ"
        "pm" -> "വൈകുന്നേരം"
        "night" -> "രാത്രി"
        else -> ""
    }

    private fun periodLabelEn(period: String?): String = when (period) {
        "am" -> "morning"
        "pm" -> "evening"
        "night" -> "night"
        else -> ""
    }

    private fun isPurePeriodUtterance(text: String): Boolean {
        val leftover = text
            .replace(Regex("\\b(?:ravile|morning|am|uchakku|afternoon|noon|vaikunneram|vaikittu|vaikitt|evening|pm|rathri|night|daily|ella\\s+divas\\w*|divasavum|nu|nnu|at|in|the)\\b|രാവിലെ|ഉച്ചയ്ക്ക്|വൈകുന്നേരം|വൈകിട്ട്|രാത്രി|എല്ലാ\\s*ദിവസവും|ദിവസവും|ആക്കൂ|ആക്ക്|മണിക്ക്", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("[\\s,.!?;:…—–।-]+"), "")
        return leftover.isEmpty()
    }

    private fun isPureTimeUtterance(coreText: String, matchedSpan: String, hasCorrectionPrefix: Boolean): Boolean {
        val normCore = normalizeMalayalamTimeForms(coreText)
        var leftover = normCore.replace(matchedSpan, " ")
        leftover = leftover.replace(CORRECTION_TRAILING_RE, " ")
        leftover = leftover.replace(
            Regex("\\b(?:ravile|morning|am|a\\.m\\.|uchakku|afternoon|noon|vaikunneram|vaikittu|vaikitt|evening|pm|p\\.m\\.|rathri|night|time|samayam|at|for|on|to|it|nu|nnu|manikku|mani|today|tomorrow|innu|naale)\\b|രാവിലെ|ഉച്ചയ്ക്ക്|വൈകുന്നേരം|വൈകിട്ട്|രാത്രി|സമയം|മണിക്ക്|മണിക്കു|മണി|ഇന്ന്|നാളെ|ആക്കൂ|ആക്ക്|ആക്കണം|ആക്കിക്കോ|മാറ്റൂ|മാറ്റ്|ക്ക്|ക്കു|ിന്|ിനു|ന്|നു", RegexOption.IGNORE_CASE),
            " "
        )
        leftover = leftover.replace(Regex("[\\s,.!?;:…—–।-]+"), "")
        return leftover.isEmpty() || (hasCorrectionPrefix && leftover.length <= 4)
    }

    private fun parseClockExpression(
        rawClause: String,
        periodHint: String?,
        allowBareCompact: Boolean,
        allowBareHourOnly: Boolean = false,
    ): ParsedClock? {
        val normClause = normalizeMalayalamTimeForms(normalizeSttSplitDigits(rawClause))

        // 1. Colon / dot clock time ("9:50", "9.50", "9.50pm", "9:50ക്ക്", "7.15ന്", "16:30").
        val colonClockRe = Regex(
            "(?<![\\d:.])(\\d{1,2})[:.](\\d{2})\\s*(a\\.?m\\.?|p\\.?m\\.?|am|pm)?\\s*(?:[-–]\\s*)?(?:manikku|manikk|mani|nu|nnu|മണിക്ക്|മണിക്കു|മണി|ക്ക്|ക്കു|ിന്|ിനു|ന്|നു)?(?=\\s|$|[.,!?])",
            RegexOption.IGNORE_CASE
        )
        colonClockRe.find(normClause)?.let { m ->
            val h = m.groupValues[1].toIntOrNull() ?: return@let
            val min = m.groupValues[2].toIntOrNull() ?: return@let
            if (h in 0..23 && min in 0..59) {
                val p = when {
                    m.groupValues[3].lowercase(Locale.ROOT).startsWith("a") -> "am"
                    m.groupValues[3].lowercase(Locale.ROOT).startsWith("p") -> "pm"
                    else -> periodHint
                }
                val h24 = resolveHour24(h, p) ?: h
                return ParsedClock(h, min, p, m.value, formatHHmm(h24, min))
            }
        }

        // 2. Compact 3-4 digit time ("950", "950ക്ക്", "950-ന്", "1230", "2150").
        // Rule: 3-4 digit number near ക്ക്/മണിക്ക്/രാത്രി/രാവിലെ or in a slot-fill/correction = H:MM / HH:MM, with minutes < 60.
        val compactRe = Regex(
            "(?<![\\d:.])(\\d{3,4})(?:\\s*[-–]?\\s*(a\\.?m\\.?|p\\.?m\\.?|am|pm))?(?:\\s*[-–]?\\s*(ക്ക്|ക്കു|ിന്|ിനു|ന്|നു|manikku|manikk|mani|nu|nnu|മണിക്ക്|മണിക്കു|മണി))?(?=\\s|$|[.,!?])",
            RegexOption.IGNORE_CASE
        )
        compactRe.findAll(normClause).forEach { m ->
            val after = normClause.substring(m.range.last + 1).trimStart()
            if (Regex("^(?:rupee|rs|inr|രൂപ|km|kg|ml|liter|litre|gram|g|%|percent|മീറ്റർ|വർഷം|ആളു|ആൾ|minutes?|mins?|min|മിനി|മിനു|seconds?|secs?|sec|സെക്കൻഡ്)", RegexOption.IGNORE_CASE).containsMatchIn(after)) {
                return@forEach
            }
            val digits = m.groupValues[1].toIntOrNull() ?: return@forEach
            val explicitAmPm = m.groupValues[2].lowercase(Locale.ROOT)
            val explicitCue = m.groupValues[3].isNotEmpty() || explicitAmPm.isNotEmpty()
            // Avoid interpreting years like 2025/2026 as 20:25 unless explicitly tagged with a time cue.
            if (!explicitCue && digits in 1900..2099) return@forEach
            if (!explicitCue && periodHint == null && !allowBareCompact) return@forEach
            val h = digits / 100
            val min = digits % 100
            if (h in 0..23 && min in 0..59) {
                val p = when {
                    explicitAmPm.startsWith("a") -> "am"
                    explicitAmPm.startsWith("p") -> "pm"
                    else -> periodHint
                }
                val h24 = resolveHour24(h, p) ?: h
                return ParsedClock(h, min, p, m.value, formatHHmm(h24, min))
            }
        }

        // 3. Spoken hour + "mani" + minute ("9 mani 50", "9 manikku 50", "9 മണി 50", "ഒമ്പത് മണി അമ്പത്").
        val maniMinRe = Regex(
            "(?:^|\\s)($NUM_TOKEN)\\s*(a\\.?m\\.?|p\\.?m\\.?|am|pm)?\\s*(?:manikku|manikk|mani|മണിക്ക്|മണിക്കു|മണി)\\s+($NUM_TOKEN)(?:\\s*(?:minutes?|mins?|min|മിനിറ്റ്|മിനിട്ട്|ക്ക്|ക്കു|ിന്|ിനു|nu|nnu|ന്|നു))?(?=\\s|$|[.,!?])",
            RegexOption.IGNORE_CASE
        )
        maniMinRe.find(normClause)?.let { m ->
            val after = normClause.substring(m.range.last + 1).trimStart()
            if (Regex("^(?:kazhinj|കഴിഞ്ഞ്)", RegexOption.IGNORE_CASE).containsMatchIn(after)) return@let
            val h = parseNumber(m.groupValues[1]) ?: return@let
            val min = parseNumber(m.groupValues[3]) ?: return@let
            if (h in 0..23 && min in 1..59) {
                val p = when {
                    m.groupValues[2].lowercase(Locale.ROOT).startsWith("a") -> "am"
                    m.groupValues[2].lowercase(Locale.ROOT).startsWith("p") -> "pm"
                    else -> periodHint
                }
                val h24 = resolveHour24(h, p) ?: h
                return ParsedClock(h, min, p, m.value, formatHHmm(h24, min))
            }
        }

        // 4. "<hour> ara" ("onpathu ara", "9 ara", "ഒമ്പത് അര").
        val mlAraRe = Regex(
            "(?:^|\\s)($NUM_TOKEN)\\s+(ara|അര)(?:\\s*(?:manikku|manikk|mani|nu|nnu|മണിക്ക്|മണിക്കു|മണി|ക്ക്|ക്കു|ിന്|ിനു|ന്|നു))?(?=\\s|$|[.,!?])",
            RegexOption.IGNORE_CASE
        )
        mlAraRe.find(normClause)?.let { m ->
            val h = parseNumber(m.groupValues[1]) ?: return@let
            if (h in 0..23) {
                val h24 = resolveHour24(h, periodHint) ?: h
                return ParsedClock(h, 30, periodHint, m.value, formatHHmm(h24, 30))
            }
        }

        // 5. Space-separated hour + minute digits ("9 50", "9 50ക്ക്", "7 15ന്").
        val spaceClockDigitsRe = Regex(
            "(?:^|\\s)(\\d{1,2})\\s+(\\d{2})(?:\\s*[-–]?\\s*)?(a\\.?m\\.?|p\\.?m\\.?|am|pm)?(?:\\s*(?:manikku|manikk|mani|nu|nnu|മണിക്ക്|മണിക്കു|മണി|ക്ക്|ക്കു|ിന്|ിനു|ന്|നു))?(?=\\s|$|[.,!?])",
            RegexOption.IGNORE_CASE
        )
        spaceClockDigitsRe.find(normClause)?.let { m ->
            val after = normClause.substring(m.range.last + 1).trimStart()
            if (Regex("^(?:rupee|rs|inr|രൂപ|km|kg|liter|litre|minute|min|മിനി|മിനു|hour|hr|മണിക്കൂർ|sec|സെക്കൻഡ്)", RegexOption.IGNORE_CASE).containsMatchIn(after)) return@let
            val h = m.groupValues[1].toIntOrNull() ?: return@let
            val min = m.groupValues[2].toIntOrNull() ?: return@let
            if (h in 0..23 && min in 0..59) {
                val p = when {
                    m.groupValues[3].lowercase(Locale.ROOT).startsWith("a") -> "am"
                    m.groupValues[3].lowercase(Locale.ROOT).startsWith("p") -> "pm"
                    else -> periodHint
                }
                val h24 = resolveHour24(h, p) ?: h
                return ParsedClock(h, min, p, m.value, formatHHmm(h24, min))
            }
        }

        // 6. Space-separated number words ("ഒമ്പത് അമ്പത്", "ഒൻപത് അമ്പത്", "നയൻ ഫിഫ്റ്റി", "nine fifty").
        val wordHourToken = NUMBER_WORDS.filterValues { it in 1..12 }.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        val wordMinToken = NUMBER_WORDS.filterValues { it in 1..59 }.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        val wordOnesToken = NUMBER_WORDS.filterValues { it in 1..9 }.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        val spaceClockWordsRe = Regex(
            "(?:^|\\s)($wordHourToken)\\s+($wordMinToken)(?:\\s+($wordOnesToken))?(?:\\s*(?:a\\.?m\\.?|p\\.?m\\.?|am|pm))?(?:ക്ക്|ക്കു|ിന്|ിനു|ന്|നു|\\s*(?:manikku|mani|nu|nnu|മണിക്ക്|മണിക്കു|മണി))?(?=\\s|$|[.,!?])",
            RegexOption.IGNORE_CASE
        )
        spaceClockWordsRe.find(normClause)?.let { m ->
            val after = normClause.substring(m.range.last + 1).trimStart()
            if (Regex("^(?:kazhinj|കഴിഞ്ഞ്|minute|min|മിനി|മിനു|hour|hr|മണിക്കൂർ|rupee|രൂപ)", RegexOption.IGNORE_CASE).containsMatchIn(after)) return@let
            val h = parseNumber(m.groupValues[1]) ?: return@let
            var min = parseNumber(m.groupValues[2]) ?: return@let
            val onesWord = m.groupValues[3]
            var matched = m.value
            if (onesWord.isNotEmpty() && min in setOf(20, 30, 40, 50)) {
                min += (parseNumber(onesWord) ?: 0)
            } else if (onesWord.isNotEmpty()) {
                matched = matched.replace(Regex("\\s+${Regex.escape(onesWord)}"), "")
            }
            if (h in 1..12 && min in 1..59) {
                val h24 = resolveHour24(h, periodHint) ?: h
                return ParsedClock(h, min, periodHint, matched, formatHHmm(h24, min))
            }
        }

        // 7. Malayalam / Manglish hour-only clock time ("4 manikku", "7 nu", "രാവിലെ 7 മണിക്ക്", "9-ന്").
        val mlClockAnyRe = Regex(
            "(?:^|\\s)($NUM_TOKEN)(?:\\s*(ara|അര))?\\s*(a\\.?m\\.?|p\\.?m\\.?|am|pm)?\\s*(?:[-–]\\s*)?(?:manikku|manikk|mani\\s+aakumbol|mani\\s+akumbol|mani|nu|nnu|മണിക്ക്|മണിക്കു|മണി\\s+ആകുമ്പോൾ|മണി\\s+ആകുമ്പോ|മണി|ക്ക്|ക്കു|ിന്|ിനു|ന്|നു)(?:\\s|$|[.,!?])",
            RegexOption.IGNORE_CASE
        )
        mlClockAnyRe.find(normClause)?.let { m ->
            val h = parseNumber(m.groupValues[1]) ?: return@let
            val min = if (m.groupValues[2].isNotEmpty()) 30 else 0
            if (h in 0..23) {
                val p = when {
                    m.groupValues[3].lowercase(Locale.ROOT).startsWith("a") -> "am"
                    m.groupValues[3].lowercase(Locale.ROOT).startsWith("p") -> "pm"
                    else -> periodHint
                }
                val h24 = resolveHour24(h, p) ?: h
                return ParsedClock(h, min, p, m.value, formatHHmm(h24, min))
            }
        }

        // 8. English "at 7 am" / "for 7 pm" / "at 7".
        val enClockAnyRe = Regex(
            "\\b(?:at|for)\\s+(\\d{1,2})\\s*(a\\.?m\\.?|p\\.?m\\.?|am|pm)?\\b",
            RegexOption.IGNORE_CASE
        )
        enClockAnyRe.find(normClause)?.let { m ->
            val h = m.groupValues[1].toIntOrNull() ?: return@let
            if (h in 0..23) {
                val p = when {
                    m.groupValues[2].lowercase(Locale.ROOT).startsWith("a") -> "am"
                    m.groupValues[2].lowercase(Locale.ROOT).startsWith("p") -> "pm"
                    else -> periodHint
                }
                val h24 = resolveHour24(h, p) ?: h
                return ParsedClock(h, 0, p, m.value, formatHHmm(h24, 0))
            }
        }

        // 9. Bare single hour for slot-fill / correction turns only (e.g. "9", "ഒമ്പത്", "നയൻ").
        if (allowBareHourOnly) {
            val bareHourRe = Regex("(?:^|\\s)($NUM_TOKEN)\\s*(a\\.?m\\.?|p\\.?m\\.?|am|pm)?(?=\\s|$|[.,!?])", RegexOption.IGNORE_CASE)
            bareHourRe.find(normClause)?.let { m ->
                val h = parseNumber(m.groupValues[1]) ?: return@let
                if (h in 1..12) {
                    val p = when {
                        m.groupValues[2].lowercase(Locale.ROOT).startsWith("a") -> "am"
                        m.groupValues[2].lowercase(Locale.ROOT).startsWith("p") -> "pm"
                        else -> periodHint
                    }
                    val h24 = resolveHour24(h, p) ?: h
                    return ParsedClock(h, 0, p, m.value, formatHHmm(h24, 0))
                }
            }
        }

        return null
    }

    private fun parseStandaloneTime(rawText: String, defaultPeriod: String?): ParsedClock? {
        val cleaned = stripWakeFiller(normalize(rawText)).replace(CORRECTION_PREFIX_RE, "").trim()
        if (cleaned.isEmpty()) return null
        val matchNorm = malayalamToManglishForMatch(cleaned)
        val period = detectDayPeriod(matchNorm) ?: detectDayPeriod(cleaned) ?: defaultPeriod
        return parseClockExpression(cleaned, period, allowBareCompact = true, allowBareHourOnly = true)
    }

    /**
     * Parses Malayalam, Manglish, and English alarm, wake-up talk alarm, and voice-only/daily reminder commands.
     * Supports compact times ("950ക്ക്"), transliterated English ("നയൻ ഫിഫ്റ്റി"), Malayalam words ("ഒമ്പത് അമ്പതിന്"),
     * context references ("ആ സമയത്ത്", "അതും"), and returns MissingTime / MissingTask when a slot is missing.
     */
    fun parseAlarmOrReminder(
        rawText: String,
        nowMs: Long = System.currentTimeMillis(),
        lastCtx: LastReminderContext? = null,
    ): AlarmParseOutcome? {
        val normalized = stripWakeFiller(normalize(rawText))
        if (normalized.isEmpty()) return null
        val matchNorm = malayalamToManglishForMatch(normalized)
        // Split on sentence boundaries (preserving decimal times like "9.50pm") and commas, pick first clause with a time expression.
        val clauses = normalized.split(Regex("(?<!\\d)\\.(?!\\d)|[,;/\\n]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val primaryClause = clauses.firstOrNull {
            HAS_TIME_EXPR_RE.containsMatchIn(normalizeMalayalamTimeForms(it)) ||
                HAS_TIME_EXPR_RE.containsMatchIn(malayalamToManglishForMatch(it)) ||
                SAME_TIME_REF_RE.containsMatchIn(it)
        } ?: clauses.firstOrNull().orEmpty().ifBlank { normalized }
        val normClause = normalizeMalayalamTimeForms(primaryClause)

        val hasMlScript = MALAYALAM_SCRIPT.containsMatchIn(normalized)
        val style = if (hasMlScript) "ml" else if (MANGLISH_HINT.containsMatchIn(normalized)) "manglish" else "en"
        val useMl = style != "en"
        val explicitTomorrow = Regex("\\b(tomorrow|naale)\\b|നാളെ", RegexOption.IGNORE_CASE).containsMatchIn(matchNorm) ||
            Regex("നാളെ").containsMatchIn(normalized)
        val explicitToday = Regex("\\b(today|innu)\\b|ഇന്ന്", RegexOption.IGNORE_CASE).containsMatchIn(matchNorm) ||
            Regex("ഇന്ന്").containsMatchIn(normalized)
        val hasDailyWord = DAILY_RE.containsMatchIn(normalized)
        val voiceOnly = ALARM_NEGATION_RE.containsMatchIn(normalized)
        val period = detectDayPeriod(matchNorm) ?: detectDayPeriod(normalized)
        val hasAlarmOrRemind = REMINDER_INTENT_RE.containsMatchIn(normalized) ||
            REMINDER_VERB_RE.containsMatchIn(normalized) ||
            REMINDER_INTENT_RE.containsMatchIn(matchNorm) ||
            REMINDER_VERB_RE.containsMatchIn(matchNorm)
        if (!hasAlarmOrRemind) return null
        val mode = detectMode("$normalized $matchNorm", primaryClause, voiceOnly)
        val hasSameTimeRef = SAME_TIME_REF_RE.containsMatchIn(normalized)
        val daily = hasDailyWord || (hasSameTimeRef && lastCtx?.daily == true)

        // 0. Context reference: "ആ സമയത്ത് വീട്ടിലേക്ക് വിളിക്കാൻ ഓർമ്മിപ്പിക്കണം" resolves time (+ daily) from last_reminder_context.
        if (hasSameTimeRef && lastCtx?.hour24 != null && lastCtx.minute != null) {
            val taskRaw = normClause.replace(SAME_TIME_REF_RE, " ")
            val resolvedTaskRaw = if (cleanTask(taskRaw).length < 2 && SAME_TASK_REF_RE.containsMatchIn(normalized) && lastCtx.task.isNotBlank()) {
                lastCtx.task
            } else if (cleanTask(taskRaw).replace(SAME_TASK_REF_RE, "").trim().isEmpty() && lastCtx.task.isNotBlank()) {
                lastCtx.task
            } else {
                taskRaw.replace(SAME_TASK_REF_RE, " ")
            }
            val cleanedTask = cleanTask(resolvedTaskRaw)
            if (cleanedTask.length < 2 && mode == MODE_REMINDER) {
                return AlarmParseOutcome.MissingTask(
                    hour24 = lastCtx.hour24,
                    minute = lastCtx.minute,
                    period = period ?: lastCtx.period,
                    daily = daily,
                    voiceOnly = voiceOnly,
                    mode = mode,
                    style = style,
                    useMl = useMl,
                )
            }
            val pEff = period ?: lastCtx.period
            val hourForSlot = if (pEff == "night" || pEff == "pm") {
                if (lastCtx.hour24 >= 12) lastCtx.hour24 else lastCtx.hour24
            } else {
                lastCtx.hour24
            }
            val finalPeriod = if (lastCtx.hour24 >= 12 && pEff == null) "pm" else pEff
            return buildClockOutcome(
                normalized,
                hourForSlot,
                lastCtx.minute,
                resolvedTaskRaw,
                finalPeriod,
                explicitTomorrow,
                explicitToday,
                nowMs,
                style,
                mode,
                daily = daily,
                voiceOnly = voiceOnly,
            )
        }

        // 1. Relative span anywhere in primary clause: "2 minute kazhinju enne vilikkanam" / "in 2 minutes" / "for 2 mins"
        val relAnyRe = Regex(
            "(?:in|after|for)?\\s*($NUM_TOKEN)\\s*-?\\s*(seconds?|secs?|sec|minutes?|mins?|min|hours?|hrs?|hr|സെക്കൻഡ്|സെക്കന്റ്|സെക്കൻഡിൽ|മിനിറ്റ്|മിനിട്ട്|മിനിട്ടു|മിനിറ്റു|മിനിറ്റിൽ|മിനിറ്റിനുള്ളിൽ|മിനിറ്റിനു|മിനിറ്റിന്|മിനുറ്റ്|മിനുട്ട്|മണിക്കൂർ|മണിക്കൂറിൽ|മണിക്കൂറിനുള്ളിൽ)(?:\\s*(?:കഴിഞ്ഞ്|കഴിഞ്ഞു|കഴിഞ്ഞാൽ|ശേഷം|kazhinju|kazhinj|kazinj|kazhinjal|aakumbol|akumbol|ullil|ulllil|after|il))?",
            RegexOption.IGNORE_CASE
        )
        val relMatch = relAnyRe.find(primaryClause)
        val hasRelCue = relMatch != null && Regex("കഴിഞ്ഞ്|കഴിഞ്ഞു|കഴിഞ്ഞാൽ|ശേഷം|kazhinj|kazinj|ullil|നുള്ളിൽ|മിനിറ്റിൽ|മണിക്കൂറിൽ|സെക്കൻഡിൽ|\\b(?:in|after|for)\\b", RegexOption.IGNORE_CASE).containsMatchIn(primaryClause)
        if (relMatch != null && hasRelCue) {
            val n = parseNumber(relMatch.groupValues[1])
            if (n != null && n > 0) {
                val unit = relMatch.groupValues[2].lowercase(Locale.ROOT)
                val mult = when {
                    unit.startsWith("h") || unit.contains("മണിക്കൂർ") -> 3600L
                    unit.startsWith("m") || unit.contains("മിനി") || unit.contains("മിനു") -> 60L
                    else -> 1L
                }
                val taskPart = primaryClause.replace(relMatch.value, " ")
                buildRelativeOutcome(n * mult, taskPart, nowMs, style, mode, daily = daily, voiceOnly = voiceOnly)?.let { return it }
            }
        }

        // 2. Unified clock parser (colon/dot, compact 3-4 digit like "950ക്ക്", mani+min, ara, space digits, Malayalam/English words).
        val parsedClock = parseClockExpression(primaryClause, period, allowBareCompact = true, allowBareHourOnly = false)
        if (parsedClock != null) {
            var taskPart = normClause.replace(parsedClock.matchedText, " ")
                .replace(Regex("\\b(?:at|for|tomorrow|today|naale|innu|ravile|uchakku|vaikunneram|vaikittu|rathri|set|an|a|wake|me|up|remind|alarm|cheyyu)\\b|നാളെ|ഇന്ന്|രാവിലെ|ഉച്ചയ്ക്ക്|വൈകുന്നേരം|വൈകിട്ട്|രാത്രി|എന്നെ", RegexOption.IGNORE_CASE), " ")
            if (cleanTask(taskPart).replace(SAME_TASK_REF_RE, "").trim().length < 2 && SAME_TASK_REF_RE.containsMatchIn(normalized) && !lastCtx?.task.isNullOrBlank()) {
                taskPart = lastCtx!!.task
            }
            val cleanedTask = cleanTask(taskPart)
            if (mode == MODE_REMINDER && (cleanedTask.length < 2 || cleanedTask.equals("enne", true))) {
                return AlarmParseOutcome.MissingTask(
                    hour24 = resolveHour24(parsedClock.hourRaw, parsedClock.period) ?: parsedClock.hourRaw,
                    minute = parsedClock.minute,
                    period = parsedClock.period,
                    daily = daily,
                    voiceOnly = voiceOnly,
                    mode = mode,
                    style = style,
                    useMl = useMl,
                )
            }
            buildClockOutcome(
                normalized,
                parsedClock.hourRaw,
                parsedClock.minute,
                taskPart,
                parsedClock.period,
                explicitTomorrow,
                explicitToday,
                nowMs,
                style,
                mode,
                daily = daily,
                voiceOnly = voiceOnly,
            )?.let { return it }
        }

        // 3. Reminder create intent with NO time parsed yet -> save pending_reminder_state and ask ONLY for missing time.
        val hasStrongCreate = STRONG_CREATE_VERB_RE.containsMatchIn(normalized) || STRONG_CREATE_VERB_RE.containsMatchIn(matchNorm)
        if (hasStrongCreate) {
            var rawTask = normClause
            if (SAME_TASK_REF_RE.containsMatchIn(normalized) && !lastCtx?.task.isNullOrBlank()) {
                val stripped = cleanTask(rawTask.replace(SAME_TASK_REF_RE, " "))
                rawTask = if (stripped.length < 2) lastCtx!!.task else stripped
            }
            val task = cleanTask(rawTask)
            return AlarmParseOutcome.MissingTime(
                task = if (task.length >= 2 && !task.equals("enne", true)) task else "",
                daily = hasDailyWord,
                voiceOnly = voiceOnly,
                mode = mode,
                period = period,
                style = style,
                useMl = useMl,
            )
        }

        return null
    }

    private fun savePendingReminder(context: Context, state: PendingReminderState) {
        val obj = JSONObject()
            .put("ts", state.ts)
            .put("task", state.task)
            .put("daily", state.daily)
            .put("voiceOnly", state.voiceOnly)
            .put("mode", state.mode)
            .put("period", state.period ?: "")
            .put("hour24", state.hour24 ?: -1)
            .put("minute", state.minute ?: -1)
            .put("awaiting", state.awaiting)
            .put("style", state.style)
        context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
            .edit().putString(KEY_PENDING_REMINDER, obj.toString()).commit()
    }

    private fun getPendingReminder(context: Context): PendingReminderState? {
        val prefs = context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PENDING_REMINDER, "")?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return try {
            val obj = JSONObject(raw)
            val ts = obj.optLong("ts", 0L)
            if (System.currentTimeMillis() - ts > CONTEXT_TTL_MS) {
                prefs.edit().remove(KEY_PENDING_REMINDER).commit()
                return null
            }
            val h = obj.optInt("hour24", -1).takeIf { it in 0..23 }
            val m = obj.optInt("minute", -1).takeIf { it in 0..59 }
            PendingReminderState(
                ts = ts,
                task = obj.optString("task", ""),
                daily = obj.optBoolean("daily", false),
                voiceOnly = obj.optBoolean("voiceOnly", true),
                mode = obj.optString("mode", MODE_REMINDER),
                period = obj.optString("period", "").ifBlank { null },
                hour24 = h,
                minute = m,
                awaiting = obj.optString("awaiting", "time"),
                style = obj.optString("style", "ml"),
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun clearPendingReminder(context: Context) {
        context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
            .edit().remove(KEY_PENDING_REMINDER).commit()
    }

    private fun saveLastReminderContext(
        context: Context,
        id: Int,
        task: String,
        hour24: Int?,
        minute: Int?,
        period: String?,
        daily: Boolean,
        voiceOnly: Boolean,
        mode: String,
    ) {
        val obj = JSONObject()
            .put("ts", System.currentTimeMillis())
            .put("id", id)
            .put("task", task)
            .put("hour24", hour24 ?: -1)
            .put("minute", minute ?: -1)
            .put("period", period ?: "")
            .put("daily", daily)
            .put("voiceOnly", voiceOnly)
            .put("mode", mode)
        context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST_REMINDER_CTX, obj.toString()).commit()
    }

    private fun getLastReminderContext(context: Context): LastReminderContext? {
        val prefs = context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_LAST_REMINDER_CTX, "")?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return try {
            val obj = JSONObject(raw)
            val ts = obj.optLong("ts", 0L)
            if (System.currentTimeMillis() - ts > CONTEXT_TTL_MS) {
                prefs.edit().remove(KEY_LAST_REMINDER_CTX).commit()
                return null
            }
            LastReminderContext(
                ts = ts,
                id = obj.optInt("id", -1),
                task = obj.optString("task", ""),
                hour24 = obj.optInt("hour24", -1).takeIf { it in 0..23 },
                minute = obj.optInt("minute", -1).takeIf { it in 0..59 },
                period = obj.optString("period", "").ifBlank { null },
                daily = obj.optBoolean("daily", false),
                voiceOnly = obj.optBoolean("voiceOnly", true),
                mode = obj.optString("mode", MODE_REMINDER),
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun formatPendingSummary(context: Context): String {
        val p = getPendingReminder(context) ?: return "none"
        val t = if (p.hour24 != null && p.minute != null) formatHHmm(p.hour24, p.minute) else "none"
        return "await=${p.awaiting} task=\"${p.task}\" daily=${p.daily} period=${p.period ?: "none"} time=$t"
    }

    private fun formatPendingActionSummary(context: Context): String {
        val slot = formatPendingSummary(context)
        if (slot != "none") return slot
        val prefs = context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PENDING_CLARIFY, "")?.trim().orEmpty()
        if (raw.isEmpty()) return "none"
        return try {
            val obj = JSONObject(raw)
            val ts = obj.optLong("ts", 0L)
            if (System.currentTimeMillis() - ts > CLARIFY_TTL_MS) return "none"
            val h = obj.optInt("hour24", -1)
            val m = obj.optInt("minute", 0)
            "confirm_tomorrow mode=${obj.optString("mode", MODE_WAKEUP)} time=${formatHHmm(h, m)} daily=${obj.optBoolean("daily", false)} task=\"${obj.optString("task", "")}\""
        } catch (_: Exception) {
            "none"
        }
    }

    private fun formatLastContextSummary(context: Context): String {
        val c = getLastReminderContext(context) ?: return "none"
        val t = if (c.hour24 != null && c.minute != null) formatHHmm(c.hour24, c.minute) else "none"
        return "id=${c.id} task=\"${c.task}\" time=$t period=${c.period ?: "none"} daily=${c.daily}"
    }

    private fun savePendingClarify(context: Context, past: AlarmParseOutcome.PastTime) {
        val obj = JSONObject()
            .put("ts", System.currentTimeMillis())
            .put("hour24", past.hour24)
            .put("minute", past.minute)
            .put("task", past.task)
            .put("mode", past.mode)
            .put("style", past.style)
            .put("daily", past.daily)
            .put("voiceOnly", past.voiceOnly)
        context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
            .edit().putString(KEY_PENDING_CLARIFY, obj.toString()).commit()
    }

    private fun clearPendingClarify(context: Context) {
        context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
            .edit().remove(KEY_PENDING_CLARIFY).commit()
    }

    private fun consumePendingClarify(context: Context): ParsedReminder? {
        val prefs = context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PENDING_CLARIFY, "")?.trim().orEmpty()
        if (raw.isEmpty()) return null
        prefs.edit().remove(KEY_PENDING_CLARIFY).commit()
        return try {
            val obj = JSONObject(raw)
            val ts = obj.optLong("ts", 0L)
            val nowMs = System.currentTimeMillis()
            if (nowMs - ts > CLARIFY_TTL_MS) return null
            val h = obj.optInt("hour24", -1)
            val m = obj.optInt("minute", 0)
            val task = obj.optString("task", "Wake up")
            val mode = obj.optString("mode", MODE_WAKEUP)
            val style = obj.optString("style", "ml")
            val daily = obj.optBoolean("daily", false)
            val voiceOnly = obj.optBoolean("voiceOnly", mode != MODE_WAKEUP)
            val slot = computeClockSlot(h, m, if (h < 12) "am" else "pm", explicitTomorrow = true, explicitToday = false, nowMs = nowMs)
            val triggerAt = (slot as? ClockSlot.Upcoming)?.triggerAtMs ?: return null
            makeScheduledReminder(triggerAt, task, nowMs, style, mode, isRelative = false, daily = daily, voiceOnly = voiceOnly)
        } catch (_: Exception) {
            null
        }
    }

    private fun scheduleAndConfirm(
        context: Context,
        reminder: ParsedReminder,
        source: String,
        useMl: Boolean,
        rawTranscript: String = "",
        normalizedText: String = "",
        action: String = "create",
        forceUpdateId: Int? = null,
        normalizedTime: String = "",
        periodHint: String? = null,
        oldTime: String = "",
    ): RouteResult {
        val triggerClock = SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date(reminder.triggerAtMs))
        val trigCal = localCal(reminder.triggerAtMs)
        val h24 = trigCal.get(Calendar.HOUR_OF_DAY)
        val minVal = trigCal.get(Calendar.MINUTE)
        val normHHmm = normalizedTime.ifBlank { formatHHmm(h24, minVal) }
        val pEff = periodHint ?: when {
            h24 in 4..11 -> "am"
            h24 in 12..18 -> "pm"
            else -> "night"
        }
        val intentName = if (reminder.mode == MODE_WAKEUP) "tool_wakeup_alarm" else "tool_reminder"
        val intentLabel = if (reminder.mode == MODE_WAKEUP) "alarm" else "reminder"
        val transcript = rawTranscript.ifBlank { reminder.task }
        ReminderDebugLog.append(context, "reminder:parsed mode=${reminder.mode} daily=${reminder.daily} voiceOnly=${reminder.voiceOnly} time=$triggerClock task=${reminder.task}")
        val (id, errorReason, updated) = scheduleExactReminderDetailedFull(context, reminder, forceUpdateId = forceUpdateId)
        val finalAction = when {
            action == "fill_slot" -> "fill_slot"
            action == "execute_pending" -> "execute_pending"
            updated || action == "update" -> "update"
            else -> "create"
        }
        if (id == null) {
            val isPerm = errorReason == "permission_denied"
            val failIntent = if (isPerm) "tool_reminder_permission" else "tool_alarm_failed"
            val cmdLog = buildTurnDebugLog(
                context = context,
                source = source,
                rawText = transcript,
                intent = intentLabel,
                task = reminder.task,
                time = triggerClock,
                dbId = "",
                scheduled = false,
                normalizedTime = normHHmm,
                action = finalAction,
                actionExecuted = false,
                oldTime = oldTime,
                newTime = normHHmm,
            ) + ", reason=$errorReason"
            Log.w(TAG, "route:$failIntent $cmdLog")
            ReminderDebugLog.append(context, cmdLog)
            LocalActivityLog.append(context, "alarm_failed", cmdLog)
            val reply = if (isPerm) {
                if (useMl) "അലാം/റിമൈൻഡർ set ചെയ്യാൻ കഴിഞ്ഞില്ല: Alarms & reminders അനുമതി ഓഫാണ്. ദയവായി അത് അനുവദിക്കുക."
                else "Alarm was NOT set: Exact alarm permission is off. Please allow Alarms & reminders for Ultron, then try again."
            } else {
                if (useMl) "അലാം/റിമൈൻഡർ set ചെയ്യാൻ കഴിഞ്ഞില്ല ($errorReason)."
                else "Failed to schedule alarm ($errorReason)."
            }
            return dualResult(failIntent, reply, cmdLog, useMl)
        }
        // Verify the alarm actually exists in persistent storage with the expected timestamp before confirming.
        val verifiedInDb = readPendingReminders(context).any {
            it.optInt("id", -1) == id && it.optLong("at", 0L) == reminder.triggerAtMs
        }
        if (!verifiedInDb) {
            val errLog = buildTurnDebugLog(
                context = context,
                source = source,
                rawText = transcript,
                intent = intentLabel,
                task = reminder.task,
                time = triggerClock,
                dbId = id.toString(),
                scheduled = false,
                normalizedTime = normHHmm,
                action = finalAction,
                actionExecuted = false,
                oldTime = oldTime,
                newTime = normHHmm,
            ) + ", reason=not_found_in_db"
            Log.e(TAG, "alarm:verify_failed $errLog")
            ReminderDebugLog.append(context, errLog)
            LocalActivityLog.append(context, "alarm_failed", errLog)
            val reply = if (useMl) "അലാം ഡാറ്റാബേസിൽ സേവ് ആയില്ല (id=$id). ദയവായി വീണ്ടും ശ്രമിക്കുക."
            else "Alarm was NOT saved in database (id=$id). Please try again."
            return dualResult("tool_alarm_failed", reply, errLog, useMl)
        }
        saveLastReminderContext(
            context = context,
            id = id,
            task = reminder.task,
            hour24 = h24,
            minute = minVal,
            period = pEff,
            daily = reminder.daily,
            voiceOnly = reminder.voiceOnly,
            mode = reminder.mode,
        )
        clearPendingReminder(context)
        clearPendingClarify(context)
        val cmdLog = buildTurnDebugLog(
            context = context,
            source = source,
            rawText = transcript,
            intent = intentLabel,
            task = reminder.task,
            time = triggerClock,
            dbId = id.toString(),
            scheduled = true,
            normalizedTime = normHHmm,
            action = finalAction,
            actionExecuted = true,
            oldTime = oldTime,
            newTime = normHHmm,
        )
        Log.i(TAG, "route:$intentName $cmdLog mode=${reminder.mode} daily=${reminder.daily} voiceOnly=${reminder.voiceOnly} updated=$updated verified=true")
        ReminderDebugLog.append(context, cmdLog)
        LocalActivityLog.append(
            context,
            if (reminder.mode == MODE_WAKEUP) "wakeup_scheduled" else if (updated) "reminder_updated" else "reminder_scheduled",
            cmdLog
        )
        val finalConfirm = if (updated) {
            val clock = formatConfirmClock(reminder.triggerAtMs)
            val pMl = dayPeriodMl(reminder.triggerAtMs)
            val dt = formatConfirmDateTime(reminder.triggerAtMs, System.currentTimeMillis(), useMl)
            when {
                useMl && reminder.daily -> "അപ്ഡേറ്റ് ചെയ്തു: ദിവസവും $pMl $clock, ${reminder.task}"
                useMl -> "അപ്ഡേറ്റ് ചെയ്തു: $dt, ${reminder.task}"
                reminder.daily -> "Updated daily reminder to $clock: ${reminder.task}"
                else -> "Updated reminder to $dt: ${reminder.task}"
            }
        } else {
            reminder.confirmReply
        }
        return dualResult(intentName, finalConfirm, cmdLog, ManglishDisplay.isMalayalamOrManglish(finalConfirm))
    }

    private data class CancelMatch(val query: String, val cancelAll: Boolean)

    private fun isReminderListQuery(matchText: String, raw: String): Boolean {
        if (!Regex("\\b(?:reminders?|alarms?)\\b", RegexOption.IGNORE_CASE).containsMatchIn(matchText)) return false
        if (HAS_CREATE_VERB_RE.containsMatchIn(matchText) || STRONG_CREATE_VERB_RE.containsMatchIn(raw)) return false
        if (HAS_TIME_EXPR_RE.containsMatchIn(matchText) || HAS_TIME_EXPR_RE.containsMatchIn(raw)) return false
        // Standalone "reminder" / "alarm" or any list/pending indicator word.
        if (Regex("^(?:reminders?|alarms?)$", RegexOption.IGNORE_CASE).matches(matchText)) return true
        return Regex("\\b(?:enthokke|ethokke|entokke|bakki\\w*|und\\w*|list|ini|show|pending|active|what|which|ethra|ippo)\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(matchText)
    }

    private fun parseCancelReminder(raw: String, matchText: String): CancelMatch? {
        // Never cancel if a create verb or new time expression is present (negation scope rule!).
        if (STRONG_CREATE_VERB_RE.containsMatchIn(raw) || HAS_TIME_EXPR_RE.containsMatchIn(raw)) return null
        val hasRem = Regex("\\b(?:reminders?|alarms?)\\b", RegexOption.IGNORE_CASE).containsMatchIn(matchText)
        val hasCancelWord = Regex("\\b(?:cancel|delete|remove|clear|stop|nirthu|nirth|venda|vendaa|ozhivakk\\w*)\\b|ഒഴിവാക്ക", RegexOption.IGNORE_CASE).containsMatchIn(matchText)
        if (!hasRem || !hasCancelWord) return null
        // Require negation/cancel to actually target the reminder/alarm itself (e.g. "reminder venda", "cancel reminder", "alarm ozhivakku").
        val hasScopedCancel = Regex("\\b(?:cancel|delete|remove|clear|stop|ozhivakk\\w*)\\b|ഒഴിവാക്ക", RegexOption.IGNORE_CASE).containsMatchIn(matchText) ||
            Regex("\\b(?:reminders?|alarms?)\\s+(?:venda\\w*|vendaa|nirth\\w*)\\b", RegexOption.IGNORE_CASE).containsMatchIn(matchText)
        if (!hasScopedCancel) return null

        val cancelAll = Regex("\\b(?:all|every|ella)\\b", RegexOption.IGNORE_CASE).containsMatchIn(matchText)
        if (cancelAll) return CancelMatch(query = "", cancelAll = true)

        val fillerWords = setOf(
            "reminder", "reminders", "alarm", "alarms", "cancel", "delete", "remove", "clear", "stop",
            "ozhivakku", "ozhivakk", "ozhivakuka", "nirthu", "nirth", "venda", "vendaa", "cheyyu", "cheyy", "chey", "please", "plz", "pls",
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

    private fun isTodayRemindersQuery(matchText: String, raw: String): Boolean {
        if (!Regex("\\b(?:reminders?|alarms?)\\b|റിമൈൻഡ", RegexOption.IGNORE_CASE).containsMatchIn(matchText)) return false
        if (HAS_CREATE_VERB_RE.containsMatchIn(matchText) || STRONG_CREATE_VERB_RE.containsMatchIn(raw)) return false
        if (HAS_TIME_EXPR_RE.containsMatchIn(matchText) || HAS_TIME_EXPR_RE.containsMatchIn(raw)) return false
        return Regex("\\b(?:innathe|innu|today'?s?)\\b|ഇന്നത്തെ|ഇന്ന്", RegexOption.IGNORE_CASE).containsMatchIn(matchText)
    }

    private fun listTodayReminders(context: Context, useMl: Boolean, source: String): RouteResult {
        val nowMs = System.currentTimeMillis()
        val nowCal = localCal(nowMs)
        val todayItems = readPendingReminders(context)
            .filter { obj ->
                val at = obj.optLong("at", 0L)
                val c = localCal(at)
                c.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR) && c.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)
            }
            .sortedBy { it.optLong("at", 0L) }
        val log = "reminder:list_today count=${todayItems.size}"
        ReminderDebugLog.append(context, log)
        LocalActivityLog.append(context, "reminder_list_today", "$log source=$source")
        if (todayItems.isEmpty()) {
            val reply = if (useMl) "ഇന്ന് റിമൈൻഡറുകൾ ഒന്നുമില്ല." else "You have no reminders today."
            return dualResult("tool_reminder_list", reply, log, useMl)
        }
        val parts = todayItems.map { obj ->
            val clock = formatConfirmClock(obj.optLong("at", 0L))
            val task = obj.optString("task", "reminder")
            if (useMl) "$clock-ന് $task" else "$clock: $task"
        }
        val reply = if (useMl) "ഇന്നത്തെ റിമൈൻഡറുകൾ: ${parts.joinToString(", ")}."
        else "Today's reminders: ${parts.joinToString("; ")}."
        return dualResult("tool_reminder_list", reply, log, useMl)
    }

    private fun listReminders(context: Context, useMl: Boolean, source: String): RouteResult {
        val pending = readPendingReminders(context).sortedBy { it.optLong("at", 0L) }
        val log = "reminder:list count=${pending.size}"
        ReminderDebugLog.append(context, log)
        Log.i(TAG, "route:tool_reminder_list source=$source $log")
        if (pending.isEmpty()) {
            val reply = if (useMl) "ഇപ്പോൾ അലാമുകളും റിമൈൻഡറുകളും ഒന്നുമില്ല." else "You have no pending alarms or reminders."
            return dualResult("tool_reminder_list", reply, log, useMl)
        }
        val nowMs = System.currentTimeMillis()
        val parts = pending.map { obj ->
            val atMs = obj.optLong("at", 0L)
            val daily = obj.optBoolean("daily", false)
            val dt = if (daily) {
                if (useMl) "ദിവസവും ${dayPeriodMl(atMs)} ${formatConfirmClock(atMs)}" else "Daily, ${formatConfirmClock(atMs)}"
            } else {
                formatConfirmDateTime(atMs, nowMs, useMl)
            }
            val task = obj.optString("task", "reminder")
            val isWake = obj.optString("mode", MODE_REMINDER) == MODE_WAKEUP
            val voiceOnly = obj.optBoolean("voiceOnly", !isWake)
            val tag = when {
                isWake -> if (useMl) " (Wake-up alarm)" else " [Wake-up]"
                voiceOnly -> if (useMl) " (വോയ്‌സ് മാത്രം)" else " [Voice-only]"
                else -> ""
            }
            if (useMl) "$dt-ന് $task$tag" else "$dt, $task$tag"
        }
        val reply = if (useMl) {
            if (pending.size == 1) "നിങ്ങൾക്ക് 1 അലാം/റിമൈൻഡർ ഉണ്ട്: ${parts[0]}."
            else "നിങ്ങൾക്ക് ${pending.size} അലാമുകൾ/റിമൈൻഡറുകൾ ഉണ്ട്: ${parts.joinToString(", ")}."
        } else {
            if (pending.size == 1) "You have 1 alarm/reminder: ${parts[0]}."
            else "You have ${pending.size} alarms/reminders: ${parts.joinToString("; ")}."
        }
        return dualResult("tool_reminder_list", reply, log, useMl)
    }

    private fun cancelReminder(context: Context, query: String, cancelAll: Boolean, useMl: Boolean, source: String): RouteResult {
        val pending = readPendingReminders(context)
        if (pending.isEmpty()) {
            val log = "reminder:cancelled count=0 reason=none_pending"
            ReminderDebugLog.append(context, log)
            val reply = if (useMl) "ക്യാൻസൽ ചെയ്യാൻ റിമൈൻഡറുകൾ ഒന്നുമില്ല." else "There are no pending reminders to cancel."
            return dualResult("tool_reminder_cancel", reply, log, useMl)
        }
        if (cancelAll) {
            for (obj in pending) cancelAlarmIntent(context, obj.optInt("id", -1))
            val count = pending.size
            writeReminders(context, emptyList())
            val log = "reminder:cancelled all=true count=$count"
            ReminderDebugLog.append(context, log)
            Log.i(TAG, "route:tool_reminder_cancel source=$source $log")
            val reply = if (useMl) "എല്ലാ $count റിമൈൻഡറുകളും ക്യാൻസൽ ചെയ്തു." else "Cancelled all $count reminders."
            return dualResult("tool_reminder_cancel", reply, log, useMl)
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
            return dualResult("tool_reminder_cancel", reply, log, useMl)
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
        return dualResult("tool_reminder_cancel", reply, log, useMl)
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

    private fun scheduleAlarmForEntry(
        context: Context,
        id: Int,
        triggerAtMs: Long,
        task: String,
        speechText: String,
        mode: String = MODE_REMINDER,
        daily: Boolean = false,
    ): String? {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (mode != MODE_WAKEUP && !ReminderDebugLog.canScheduleExactAlarms(context)) {
            return "permission_denied"
        }
        val intent = Intent(context, ReminderAlarmReceiver::class.java).apply {
            action = ReminderAlarmReceiver.ACTION_TRIGGER
            putExtra(ReminderAlarmReceiver.EXTRA_ID, id)
            putExtra(ReminderAlarmReceiver.EXTRA_TASK, task)
            putExtra(ReminderAlarmReceiver.EXTRA_SPEECH, speechText)
            putExtra(ReminderAlarmReceiver.EXTRA_MODE, mode)
            putExtra(ReminderAlarmReceiver.EXTRA_DAILY, daily)
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(context, id, intent, piFlags)
        return try {
            if (mode == MODE_WAKEUP) {
                // setAlarmClock bypasses Doze, shows the alarm clock icon, and grants Android 12-16
                // background full-screen intent / foreground service launch priority.
                val showIntent = Intent(context, WakeUpActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                val showPi = PendingIntent.getActivity(context, id + 20_000, showIntent, piFlags)
                alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAtMs, showPi), pendingIntent)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
            } else {
                alarmManager.setExact(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
            }
            null
        } catch (se: SecurityException) {
            Log.e(TAG, "Exact alarm SecurityException for id=$id mode=$mode", se)
            "permission_denied"
        } catch (e: Exception) {
            Log.e(TAG, "Alarm schedule exception for id=$id mode=$mode", e)
            e.message ?: e.javaClass.simpleName
        }
    }

    private fun rollToNextFutureOccurrence(atMs: Long, nowMs: Long): Long {
        val cal = localCal(atMs)
        while (cal.timeInMillis <= nowMs + 1_000L) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }

    /** Called by ReminderAlarmReceiver when a daily recurring reminder fires to arm tomorrow at the same local time. */
    fun rescheduleDailyNextDay(context: Context, id: Int) {
        try {
            val prefs = context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString(KEY_ITEMS, "[]") ?: "[]")
            val nowMs = System.currentTimeMillis()
            var changed = false
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optInt("id", -1) != id) continue
                if (!obj.optBoolean("daily", false)) return
                val nextAt = rollToNextFutureOccurrence(obj.optLong("at", nowMs), nowMs + 60_000L)
                val task = obj.optString("task", "reminder")
                val speech = obj.optString("speech", "Time to $task.")
                val mode = obj.optString("mode", MODE_REMINDER)
                obj.put("at", nextAt)
                changed = true
                val err = scheduleAlarmForEntry(context, id, nextAt, task, speech, mode, daily = true)
                val nextClock = SimpleDateFormat("yyyy-MM-dd HH:mm z", Locale.US).format(Date(nextAt))
                ReminderDebugLog.append(context, "reminder:daily_rescheduled id=$id next=$nextClock ok=${err == null}${if (err != null) " err=$err" else ""}")
                break
            }
            if (changed) {
                prefs.edit().putString(KEY_ITEMS, arr.toString()).commit()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to reschedule daily reminder id=$id", e)
        }
    }

    /** Called by BootReceiver after reboot/update/time change to re-arm all upcoming persisted reminders & alarms. */
    fun rescheduleAllPending(context: Context) {
        val now = System.currentTimeMillis()
        val prefs = context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
        val rawArr = try { JSONArray(prefs.getString(KEY_ITEMS, "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
        val kept = mutableListOf<JSONObject>()
        for (i in 0 until rawArr.length()) {
            val obj = rawArr.optJSONObject(i) ?: continue
            val daily = obj.optBoolean("daily", false)
            var at = obj.optLong("at", 0L)
            if (daily && at <= now + 1_000L) {
                at = rollToNextFutureOccurrence(at, now)
                obj.put("at", at)
                kept.add(obj)
            } else if (at > now + 1_000L) {
                kept.add(obj)
            }
        }
        writeReminders(context, kept)
        var rescheduled = 0
        for (obj in kept) {
            val id = obj.optInt("id", -1)
            val at = obj.optLong("at", 0L)
            val task = obj.optString("task", "reminder")
            val speech = obj.optString("speech", "Time to $task.")
            val mode = obj.optString("mode", MODE_REMINDER)
            val daily = obj.optBoolean("daily", false)
            if (id > 0 && scheduleAlarmForEntry(context, id, at, task, speech, mode, daily = daily) == null) {
                rescheduled += 1
            }
        }
        ReminderDebugLog.append(context, "reminder:rescheduled count=$rescheduled total=${kept.size}")
    }

    /** Returns a JSON array string of all upcoming alarms & reminders for the UI. */
    fun getPendingRemindersJson(context: Context): String {
        val nowMs = System.currentTimeMillis()
        val arr = JSONArray()
        val pending = readPendingReminders(context).sortedBy { it.optLong("at", 0L) }
        for (obj in pending) {
            val at = obj.optLong("at", 0L)
            val daily = obj.optBoolean("daily", false)
            val voiceOnly = obj.optBoolean("voiceOnly", obj.optString("mode", MODE_REMINDER) != MODE_WAKEUP)
            val dt = formatConfirmDateTime(at, nowMs, useMl = false)
            arr.put(JSONObject().apply {
                put("id", obj.optInt("id", -1))
                put("at", at)
                put("dateTime", if (daily) "Daily, ${formatConfirmClock(at)}" else dt)
                put("task", obj.optString("task", "reminder"))
                put("mode", obj.optString("mode", MODE_REMINDER))
                put("daily", daily)
                put("voiceOnly", voiceOnly)
            })
        }
        return arr.toString()
    }

    /** Cancels a specific alarm/reminder by id (used by the UI Cancel button). */
    fun cancelReminderById(context: Context, id: Int): Boolean {
        val pending = readPendingReminders(context)
        val match = pending.firstOrNull { it.optInt("id", -1) == id } ?: return false
        cancelAlarmIntent(context, id)
        val remaining = pending.filter { it.optInt("id", -1) != id }
        writeReminders(context, remaining)
        ReminderDebugLog.append(context, "reminder:cancelled id=$id task=${match.optString("task", "")} src=ui")
        return true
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

    private fun normalizedTaskTokens(task: String): Set<String> {
        val stop = setOf("the", "a", "an", "to", "for", "my", "check", "your", "reminder", "alarm", "daily", "voice")
        return task.lowercase(Locale.ROOT)
            .split(Regex("[^\\p{L}\\p{M}\\p{N}]+"))
            .filter { it.length >= 3 && it !in stop }
            .toSet()
    }

    private fun findSimilarReminder(existing: List<JSONObject>, candidate: ParsedReminder): JSONObject? {
        val candTask = candidate.task.trim().lowercase(Locale.ROOT)
        val candTokens = normalizedTaskTokens(candidate.task)
        val candCal = localCal(candidate.triggerAtMs)
        val candH = candCal.get(Calendar.HOUR_OF_DAY)
        val candM = candCal.get(Calendar.MINUTE)
        return existing.firstOrNull { obj ->
            val oldTask = obj.optString("task", "").trim().lowercase(Locale.ROOT)
            if (oldTask.isNotEmpty() && oldTask == candTask) return@firstOrNull true
            val oldTokens = normalizedTaskTokens(oldTask)
            if (candTokens.isNotEmpty() && oldTokens.isNotEmpty() && candTokens == oldTokens) return@firstOrNull true
            val oldCal = localCal(obj.optLong("at", 0L))
            oldCal.get(Calendar.HOUR_OF_DAY) == candH &&
                oldCal.get(Calendar.MINUTE) == candM &&
                obj.optString("mode", MODE_REMINDER) == candidate.mode &&
                obj.optBoolean("daily", false) == candidate.daily
        }
    }

    private fun scheduleExactReminderDetailedFull(
        context: Context,
        reminder: ParsedReminder,
        forceUpdateId: Int? = null,
    ): Triple<Int?, String, Boolean> {
        val triggerClock = SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date(reminder.triggerAtMs))
        val pending = readPendingReminders(context)
        val forcedTarget = forceUpdateId?.let { targetId -> pending.firstOrNull { it.optInt("id", -1) == targetId } }
        val similar = forcedTarget ?: findSimilarReminder(pending, reminder)
        val reuseId = similar?.optInt("id", -1)?.takeIf { it > 0 }
        val id = reuseId ?: nextReminderId(context)
        if (similar != null) {
            // Cancel the old AlarmManager trigger first so old time (e.g. 9:00) can never still fire after correction to 9:50.
            cancelAlarmIntent(context, similar.optInt("id", -1))
        }
        val err = scheduleAlarmForEntry(context, id, reminder.triggerAtMs, reminder.task, reminder.speechText, reminder.mode, daily = reminder.daily)
        if (err != null) {
            ReminderDebugLog.append(context, "alarm:scheduled mode=${reminder.mode} daily=${reminder.daily} voiceOnly=${reminder.voiceOnly} triggerAt=$triggerClock exact=false reason=$err")
            return Triple(null, err, false)
        }
        val updated = similar != null
        if (updated) {
            val oldId = similar!!.optInt("id", -1)
            if (oldId > 0 && oldId != id) cancelAlarmIntent(context, oldId)
            val kept = pending.filter { it.optInt("id", -1) != oldId && it.optInt("id", -1) != id }.toMutableList()
            kept.add(reminderToJson(id, reminder))
            writeReminders(context, kept)
            ReminderDebugLog.append(context, "reminder:updated id=$id mode=${reminder.mode} daily=${reminder.daily} voiceOnly=${reminder.voiceOnly} triggerAt=$triggerClock task=${reminder.task}")
        } else {
            saveReminder(context, id, reminder)
            ReminderDebugLog.append(context, "alarm:scheduled mode=${reminder.mode} daily=${reminder.daily} voiceOnly=${reminder.voiceOnly} triggerAt=$triggerClock exact=true id=$id")
        }
        return Triple(id, "", updated)
    }

    fun scheduleExactReminderDetailed(context: Context, reminder: ParsedReminder): Pair<Int?, String> {
        val (id, err, _) = scheduleExactReminderDetailedFull(context, reminder)
        return id to err
    }

    /**
     * Schedules an exact reminder or wake-up alarm via AlarmManager.
     * Returns null when exact alarm permission is denied or scheduling throws.
     */
    fun scheduleExactReminder(context: Context, reminder: ParsedReminder): Int? =
        scheduleExactReminderDetailed(context, reminder).first

    private fun reminderToJson(id: Int, reminder: ParsedReminder): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("at", reminder.triggerAtMs)
            put("task", reminder.task)
            put("speech", reminder.speechText)
            put("mode", reminder.mode)
            put("daily", reminder.daily)
            put("voiceOnly", reminder.voiceOnly)
        }

    private fun saveReminder(context: Context, id: Int, reminder: ParsedReminder) {
        try {
            val prefs = context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString(KEY_ITEMS, "[]") ?: "[]")
            arr.put(reminderToJson(id, reminder))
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
            return dualResult("tool_memory_save", ask, log, useMl)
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
            return dualResult("tool_memory_save", msg, res.log, useMl)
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
        return dualResult("tool_memory_save", reply, res.log, useMl)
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
        return dualResult("tool_memory_list", reply, log, useMl)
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
            return dualResult("tool_memory_delete", reply, log, useMl)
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
        return dualResult("tool_memory_delete", reply, res.log, useMl)
    }
}
