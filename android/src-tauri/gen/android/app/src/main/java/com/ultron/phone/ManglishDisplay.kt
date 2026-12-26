package com.ultron.phone

import org.json.JSONObject
import java.util.Locale

/**
 * Bidirectional Manglish <-> Malayalam Unicode helper + Dual Reply ({ display, speech }) parser.
 *
 * Rules:
 * - Screen / LockedChatHistory: ALWAYS `display` (Latin Manglish, zero U+0D00-U+0D7F characters).
 * - TTS (primary & fallback): ALWAYS `speech` (proper Malayalam script with Malayalam number/date words).
 *   If `speech` is missing, transliterate `display` to Malayalam script before TTS — never pass raw Latin Manglish to ml-IN TTS.
 */
object ManglishDisplay {
    private val ML_SCRIPT_RE = Regex("[\\u0D00-\\u0D7F]")

    private val VOWELS = mapOf(
        'അ' to "a", 'ആ' to "aa", 'ഇ' to "i", 'ഈ' to "ee", 'ഉ' to "u", 'ഊ' to "oo",
        'ഋ' to "ru", 'എ' to "e", 'ഏ' to "e", 'ഐ' to "ai", 'ഒ' to "o", 'ഓ' to "o", 'ഔ' to "au",
    )
    private val MATRAS = mapOf(
        'ാ' to "aa", 'ി' to "i", 'ീ' to "ee", 'ു' to "u", 'ൂ' to "oo",
        'ൃ' to "ru", 'െ' to "e", 'േ' to "e", 'ൈ' to "ai", 'ൊ' to "o", 'ോ' to "o", 'ൗ' to "au", 'ൌ' to "au",
    )
    private val CONSONANTS = mapOf(
        'ക' to "k", 'ഖ' to "kh", 'ഗ' to "g", 'ഘ' to "gh", 'ങ' to "ng",
        'ച' to "ch", 'ഛ' to "chh", 'ജ' to "j", 'ഝ' to "jh", 'ഞ' to "nj",
        'ട' to "t", 'ഠ' to "th", 'ഡ' to "d", 'ഢ' to "dh", 'ണ' to "n",
        'ത' to "th", 'ഥ' to "th", 'ദ' to "d", 'ധ' to "dh", 'ന' to "n", 'ഩ' to "n",
        'പ' to "p", 'ഫ' to "ph", 'ബ' to "b", 'ഭ' to "bh", 'മ' to "m",
        'യ' to "y", 'ര' to "r", 'റ' to "r", 'ല' to "l", 'ള' to "l", 'ഴ' to "zh",
        'വ' to "v", 'ശ' to "sh", 'ഷ' to "sh", 'സ' to "s", 'ഹ' to "h",
    )
    private val CHILLU = mapOf(
        'ൺ' to "n", 'ൻ' to "n", 'ർ' to "r", 'ൽ' to "l", 'ൾ' to "l", 'ൿ' to "k",
    )
    private val DIGITS = mapOf(
        '൦' to "0", '൧' to "1", '൨' to "2", '൩' to "3", '൪' to "4",
        '൫' to "5", '൬' to "6", '൭' to "7", '൮' to "8", '൯' to "9",
    )
    private val COMMON_WORDS = listOf(
        "സുപ്രഭാതം" to "Suprabhatham",
        "കൊച്ചി" to "Kochi",
        "കേരളം" to "Keralam",
        "കേരള" to "Kerala",
        "വാർത്തകൾ" to "varthakal",
        "വാർത്ത" to "vartha",
        "കാലാവസ്ഥ" to "kalavastha",
        "ട്രാഫിക്" to "traffic",
        "റിമൈൻഡറുകൾ" to "reminders",
        "റിമൈൻഡർ" to "reminder",
        "അലാം" to "alarm",
        "ഇന്നത്തെ" to "innathe",
        "ഇന്ന്" to "innu",
        "നാളെ" to "naale",
        "രാവിലെ" to "ravile",
        "വൈകുന്നേരം" to "vaikunneram",
        "രാത്രി" to "rathri",
        "മഴ" to "mazha",
        "ചിലവ്" to "chilavu",
        "രൂപ" to "roopa",
        "ശതമാനം" to "%",
        "ഡിഗ്രി" to "degree",
        "സെൽഷ്യസ്" to "C",
        "ഹ്യുമിഡിറ്റി" to "humidity",
        "കിലോമീറ്റർ" to "km",
        "മണിക്കൂറിൽ" to "km/h",
        "ഇപ്പോൾ" to "ippol",
        "കഴിഞ്ഞുപോയി" to "kazhinjupoyi",
        "ഓർമ്മിപ്പിക്കാൻ" to "ormippikkan",
        "ഓർമ്മിപ്പിക്കാം" to "ormippikkam",
        "എഴുന്നേൽക്കുക" to "ezhunelkkuka",
        "എഴുന്നേറ്റു" to "ezhunettu",
        "ലഭ്യമല്ല" to "labhyamalla",
        "ഒന്നുമില്ല" to "onnumilla",
        "കഴിഞ്ഞില്ല" to "kazhinjilla",
        "ശരി" to "sheri",
        "ആണ്" to "aanu",
        "ആയി" to "aayi",
        "ഉണ്ട്" to "undu",
        "ഇല്ല" to "illa",
        "വേണം" to "venam",
        "വേണ്ട" to "venda",
        "മതി" to "mathi",
        "അതെ" to "athe",
        "ന്യൂസ്" to "News",
        "കിട്ടിയില്ല" to "kittiyilla",
        "വീണ്ടും" to "veendum",
        "നോക്കട്ടെ" to "nokkatte",
    )

    private val ML_UNITS = arrayOf(
        "പൂജ്യം", "ഒന്ന്", "രണ്ട്", "മൂന്ന്", "നാല്", "അഞ്ച്", "ആറ്", "ഏഴ്", "എട്ട്", "ഒൻപത്",
        "പത്ത്", "പതിനൊന്ന്", "പന്ത്രണ്ട്", "പതിമൂന്ന്", "പതിനാല്", "പതിനഞ്ച്", "പതിനാറ്", "പതിനേഴ്", "പതിനെട്ട്", "പത്തൊൻപത്"
    )
    private val ML_TENS = arrayOf("", "", "ഇരുപത്", "മുപ്പത്", "നാൽപ്പത്", "അൻപത്", "അറുപത്", "എഴുപത്", "എൺപത്", "തൊണ്ണൂറ്")
    private val ML_TENS_JOIN = arrayOf("", "", "ഇരുപത്തി", "മുപ്പത്തി", "നാൽപ്പത്തി", "അൻപത്തി", "അറുപത്തി", "എഴുപത്തി", "എൺപത്തി", "തൊണ്ണൂറ്റി")
    private val ML_HUNDREDS = arrayOf("", "നൂറ്", "ഇരുന്നൂറ്", "മുന്നൂറ്", "നാനൂറ്", "അഞ്ഞൂറ്", "അറുനൂറ്", "എഴുനൂറ്", "എണ്ണൂറ്", "തൊള്ളായിരം")
    private val ML_HUNDREDS_JOIN = arrayOf("", "നൂറ്റി", "ഇരുന്നൂറ്റി", "മുന്നൂറ്റി", "നാനൂറ്റി", "അഞ്ഞൂറ്റി", "അറുനൂറ്റി", "എഴുനൂറ്റി", "എണ്ണൂറ്റി", "തൊള്ളായിരത്തി")

    private val MONTHS_ML = mapOf(
        "jan" to "ജനുവരി", "january" to "ജനുവരി",
        "feb" to "ഫെബ്രുവരി", "february" to "ഫെബ്രുവരി",
        "mar" to "മാർച്ച്", "march" to "മാർച്ച്",
        "apr" to "ഏപ്രിൽ", "april" to "ഏപ്രിൽ",
        "may" to "മേയ്",
        "jun" to "ജൂൺ", "june" to "ജൂൺ",
        "jul" to "ജൂലൈ", "july" to "ജൂലൈ",
        "aug" to "ഓഗസ്റ്റ്", "august" to "ഓഗസ്റ്റ്",
        "sep" to "സെപ്റ്റംബർ", "sept" to "സെപ്റ്റംബർ", "september" to "സെപ്റ്റംബർ",
        "oct" to "ഒക്ടോബർ", "october" to "ഒക്ടോബർ",
        "nov" to "നവംബർ", "november" to "നവംബർ",
        "dec" to "ഡിസംബർ", "december" to "ഡിസംബർ",
    )

    private val MANGLISH_WORD_TO_ML = listOf(
        Regex("\\bnews\\s+kittiyilla,\\s*veendum\\s+nokkatte\\??", RegexOption.IGNORE_CASE) to "ന്യൂസ് കിട്ടിയില്ല, വീണ്ടും നോക്കട്ടെ?",
        Regex("\\bsuprabhatham\\b", RegexOption.IGNORE_CASE) to "സുപ്രഭാതം",
        Regex("\\bgood\\s+morning\\b", RegexOption.IGNORE_CASE) to "ഗുഡ് മോർണിംഗ്",
        Regex("\\bkochi\\b", RegexOption.IGNORE_CASE) to "കൊച്ചി",
        Regex("\\bkeralam\\b", RegexOption.IGNORE_CASE) to "കേരളം",
        Regex("\\bkerala\\b", RegexOption.IGNORE_CASE) to "കേരള",
        Regex("\\bernakulam\\b", RegexOption.IGNORE_CASE) to "എറണാകുളം",
        Regex("\\bvarthakal\\b", RegexOption.IGNORE_CASE) to "വാർത്തകൾ",
        Regex("\\bvartha\\b", RegexOption.IGNORE_CASE) to "വാർത്ത",
        Regex("\\bkalavastha\\b", RegexOption.IGNORE_CASE) to "കാലാവസ്ഥ",
        Regex("\\btraffic\\b", RegexOption.IGNORE_CASE) to "ട്രാഫിക്",
        Regex("\\bnews\\b", RegexOption.IGNORE_CASE) to "ന്യൂസ്",
        Regex("\\bweather\\b", RegexOption.IGNORE_CASE) to "കാലാവസ്ഥ",
        Regex("\\bhumidity\\b", RegexOption.IGNORE_CASE) to "ഹ്യുമിഡിറ്റി",
        Regex("\\bmazha\\b|\\brain\\b", RegexOption.IGNORE_CASE) to "മഴ",
        Regex("\\breminders?\\b", RegexOption.IGNORE_CASE) to "റിമൈൻഡർ",
        Regex("\\balarm\\b", RegexOption.IGNORE_CASE) to "അലാം",
        Regex("\\binnathe\\b", RegexOption.IGNORE_CASE) to "ഇന്നത്തെ",
        Regex("\\binnu\\b", RegexOption.IGNORE_CASE) to "ഇന്ന്",
        Regex("\\bnaale\\b", RegexOption.IGNORE_CASE) to "നാളെ",
        Regex("\\bippol\\b|\\bippo\\b", RegexOption.IGNORE_CASE) to "ഇപ്പോൾ",
        Regex("\\bravile\\b", RegexOption.IGNORE_CASE) to "രാവിലെ",
        Regex("\\bvaikunneram\\b|\\bvaikittu\\b", RegexOption.IGNORE_CASE) to "വൈകുന്നേരം",
        Regex("\\brathri\\b", RegexOption.IGNORE_CASE) to "രാത്രി",
        Regex("\\bithaanu\\b", RegexOption.IGNORE_CASE) to "ഇതാണ്",
        Regex("\\baan[eu]\\b|\\baanu\\b", RegexOption.IGNORE_CASE) to "ആണ്",
        Regex("\\baayi\\b", RegexOption.IGNORE_CASE) to "ആയി",
        Regex("\\bennu\\b", RegexOption.IGNORE_CASE) to "എന്ന്",
        Regex("\\bkittiyilla\\b", RegexOption.IGNORE_CASE) to "കിട്ടിയില്ല",
        Regex("\\bveendum\\b", RegexOption.IGNORE_CASE) to "വീണ്ടും",
        Regex("\\bnokkatte\\b", RegexOption.IGNORE_CASE) to "നോക്കട്ടെ",
        Regex("\\bcheythu\\b", RegexOption.IGNORE_CASE) to "ചെയ്തു",
        Regex("\\bcheyyu\\b", RegexOption.IGNORE_CASE) to "ചെയ്യൂ",
        Regex("\\bcheyyam\\b", RegexOption.IGNORE_CASE) to "ചെയ്യാം",
        Regex("\\bparayu\\b|\\bpara\\b", RegexOption.IGNORE_CASE) to "പറയൂ",
        Regex("\\bparayam\\b", RegexOption.IGNORE_CASE) to "പറയാം",
        Regex("\\bnjan\\b", RegexOption.IGNORE_CASE) to "ഞാൻ",
        Regex("\\bnee\\b", RegexOption.IGNORE_CASE) to "നീ",
        Regex("\\bundu?\\b", RegexOption.IGNORE_CASE) to "ഉണ്ട്",
        Regex("\\billa\\b", RegexOption.IGNORE_CASE) to "ഇല്ല",
        Regex("\\bvenam\\b", RegexOption.IGNORE_CASE) to "വേണം",
        Regex("\\bvenda\\b", RegexOption.IGNORE_CASE) to "വേണ്ട",
        Regex("\\bsheri\\b|\\bseri\\b", RegexOption.IGNORE_CASE) to "ശരി",
        Regex("\\bmathi\\b", RegexOption.IGNORE_CASE) to "മതി",
        Regex("\\bathe\\b", RegexOption.IGNORE_CASE) to "അതെ",
        Regex("\\bchilavu?\\b|\\bchelavu?\\b", RegexOption.IGNORE_CASE) to "ചിലവ്",
        Regex("\\broopa\\b|\\brupees?\\b", RegexOption.IGNORE_CASE) to "രൂപ",
        Regex("\\bezhunettu\\b", RegexOption.IGNORE_CASE) to "എഴുന്നേറ്റു",
        Regex("\\bormippikkan\\b", RegexOption.IGNORE_CASE) to "ഓർമ്മിപ്പിക്കാൻ",
        Regex("\\bormippikkam\\b", RegexOption.IGNORE_CASE) to "ഓർമ്മിപ്പിക്കാം",
        Regex("\\bkazhinjupoyi\\b", RegexOption.IGNORE_CASE) to "കഴിഞ്ഞുപോയി",
        Regex("\\bset\\s+cheythu\\b", RegexOption.IGNORE_CASE) to "സെറ്റ് ചെയ്തു",
        Regex("\\bstop\\b", RegexOption.IGNORE_CASE) to "സ്റ്റോപ്പ്",
        Regex("\\bsnooze\\b", RegexOption.IGNORE_CASE) to "സ്നൂസ്",
        Regex("\\bchaya\\b", RegexOption.IGNORE_CASE) to "ചായ",
        Regex("\\bpetrol\\w*", RegexOption.IGNORE_CASE) to "പെട്രോൾ",
        Regex("\\bfood\\b", RegexOption.IGNORE_CASE) to "ഭക്ഷണം",
        Regex("\\btravel\\b", RegexOption.IGNORE_CASE) to "യാത്ര",
        Regex("\\bbills?\\b", RegexOption.IGNORE_CASE) to "ബിൽ",
        Regex("\\bshopping\\b", RegexOption.IGNORE_CASE) to "ഷോപ്പിംഗ്",
        Regex("\\bsave\\s+cheythu\\b", RegexOption.IGNORE_CASE) to "സേവ് ചെയ്തു",
        Regex("\\bplay\\s+cheyyunnu\\b", RegexOption.IGNORE_CASE) to "പ്ലേ ചെയ്യുന്നു",
    )

    private val MANGLISH_HINT_RE = Regex(
        "\\b(aanu|aane|aano|alle|ennu|cheyyu|cheythu|cheyyam|cheyyano|chey|njan|nee|ente|ninte|entha|enthu|enthokke|engane|ethra|illa|undu|und|venam|venda|parayu|parayam|para|kittiyilla|veendum|nokkatte|vartha|varthakal|innathe|puthiya|aayi|mazha|kochi|ernakulam|kerala|keralam|naale|innu|ippo|ippol|ravile|uchakku|vaikunneram|vaikittu|rathri|poyi|vannu|koode|kooduthal|kurichu|kurich|sheri|seri|mathi|athe|ezhunettu|ezhunelkkuka|kalavastha|chilavu|chelavu|roopa|maasam|ormichu|ormippikkan|ormippikkam|kazhinju|kazhinjupoyi|manassilayilla|labhyamalla|onnumilla|suprabhatham|ithaanu|ithu|athu|nirthu|chaya)\\b",
        RegexOption.IGNORE_CASE
    )

    private val LAT_CONSONANTS = listOf(
        "chh" to "ഛ", "ch" to "ച", "kh" to "ഖ", "gh" to "ഘ", "ng" to "ങ", "nj" to "ഞ",
        "jh" to "ഝ", "th" to "ത", "dh" to "ധ", "ph" to "ഫ", "bh" to "ഭ", "sh" to "ശ", "zh" to "ഴ",
        "k" to "ക", "g" to "ഗ", "j" to "ജ", "t" to "ട", "d" to "ഡ", "n" to "ന",
        "p" to "പ", "b" to "ബ", "m" to "മ", "y" to "യ", "r" to "ര", "l" to "ല",
        "v" to "വ", "w" to "വ", "s" to "സ", "h" to "ഹ", "f" to "ഫ", "z" to "സ",
    )
    private val LAT_VOWELS_IND = listOf(
        "aa" to "ആ", "ee" to "ഈ", "oo" to "ഊ", "ai" to "ഐ", "au" to "ഔ",
        "a" to "അ", "i" to "ഇ", "u" to "ഉ", "e" to "എ", "o" to "ഒ",
    )
    private val LAT_VOWELS_MATRA = listOf(
        "aa" to "ാ", "ee" to "ീ", "oo" to "ൂ", "ai" to "ൈ", "au" to "ൗ",
        "a" to "", "i" to "ി", "u" to "ു", "e" to "െ", "o" to "ൊ",
    )

    data class DualReply(val display: String, val speech: String, val isJson: Boolean)

    fun hasMalayalamScript(text: String): Boolean = ML_SCRIPT_RE.containsMatchIn(text)

    fun isMalayalamOrManglish(text: String): Boolean =
        hasMalayalamScript(text) || MANGLISH_HINT_RE.containsMatchIn(text)

    fun toDisplayManglish(text: String): String {
        if (!hasMalayalamScript(text)) return text
        var src = text.replace("\u200c", "").replace("\u200d", "")
        for ((k, v) in COMMON_WORDS) {
            src = src.replace(k, v)
        }
        val sb = StringBuilder(src.length)
        var i = 0
        while (i < src.length) {
            val ch = src[i]
            val next = if (i + 1 < src.length) src[i + 1] else '\u0000'
            when {
                VOWELS.containsKey(ch) -> sb.append(VOWELS[ch])
                CONSONANTS.containsKey(ch) -> {
                    val base = CONSONANTS[ch]
                    when {
                        next == '്' -> { sb.append(base); i += 1 }
                        MATRAS.containsKey(next) -> { sb.append(base).append(MATRAS[next]); i += 1 }
                        else -> {
                            val wordEnd = next == '\u0000' || next.isWhitespace() || next in ".,!?;:()-/\"'"
                            sb.append(base)
                            if (!wordEnd) sb.append('a')
                        }
                    }
                }
                CHILLU.containsKey(ch) -> sb.append(CHILLU[ch])
                ch == 'ം' -> sb.append('m')
                ch == 'ഃ' -> sb.append('h')
                ch == '്' -> {}
                MATRAS.containsKey(ch) -> sb.append(MATRAS[ch])
                DIGITS.containsKey(ch) -> sb.append(DIGITS[ch])
                ch !in '\u0D00'..'\u0D7F' -> sb.append(ch)
            }
            i += 1
        }
        return sb.toString()
            .replace(Regex("\\s+([.,!?;:])"), "$1")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
    }

    fun numberToMalayalamWords(n: Long): String {
        val v = kotlin.math.abs(n)
        return when {
            v < 20L -> ML_UNITS[v.toInt()]
            v < 100L -> {
                val t = (v / 10L).toInt()
                val r = (v % 10L).toInt()
                if (r == 0) ML_TENS[t] else "${ML_TENS_JOIN[t]}${ML_UNITS[r]}"
            }
            v < 1000L -> {
                val h = (v / 100L).toInt()
                val r = v % 100L
                if (r == 0L) ML_HUNDREDS[h] else "${ML_HUNDREDS_JOIN[h]} ${numberToMalayalamWords(r)}"
            }
            v < 100000L -> {
                val th = v / 1000L
                val r = v % 1000L
                val head = if (th == 1L) (if (r == 0L) "ആയിരം" else "ആയിരത്തി")
                else "${numberToMalayalamWords(th)} ${if (r == 0L) "ആയിരം" else "ആയിരത്തി"}"
                if (r == 0L) head else "$head ${numberToMalayalamWords(r)}"
            }
            else -> v.toString()
        }
    }

    fun normalizeSpeechNumbersMl(text: String): String {
        var out = text
        out = Regex("\\b(\\d{1,2}):(\\d{2})\\s*(am|pm|a\\.m\\.|p\\.m\\.)?\\b", RegexOption.IGNORE_CASE).replace(out) { m ->
            val h = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            val min = m.groupValues[2].toIntOrNull() ?: return@replace m.value
            if (h > 23 || min > 59) return@replace m.value
            val ap = m.groupValues[3].lowercase(Locale.ROOT)
            val period = when {
                ap.startsWith("a") -> "രാവിലെ "
                ap.startsWith("p") && h in 7..11 -> "രാത്രി "
                ap.startsWith("p") -> "വൈകുന്നേരം "
                else -> ""
            }
            val h12 = if (h % 12 == 0) 12 else h % 12
            val minPart = when (min) { 0 -> "മണി"; 30 -> "അര"; else -> numberToMalayalamWords(min.toLong()) }
            "$period${numberToMalayalamWords(h12.toLong())} $minPart"
        }
        val monPat = "jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t|tember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?"
        out = Regex("\\b(\\d{1,2})\\s+($monPat)\\b", RegexOption.IGNORE_CASE).replace(out) { m ->
            val mon = MONTHS_ML[m.groupValues[2].lowercase(Locale.ROOT)] ?: return@replace m.value
            val day = m.groupValues[1].toLongOrNull() ?: return@replace m.value
            "$mon ${numberToMalayalamWords(day)}"
        }
        out = Regex("\\b($monPat)\\s+(\\d{1,2})\\b", RegexOption.IGNORE_CASE).replace(out) { m ->
            val mon = MONTHS_ML[m.groupValues[1].lowercase(Locale.ROOT)] ?: return@replace m.value
            val day = m.groupValues[2].toLongOrNull() ?: return@replace m.value
            "$mon ${numberToMalayalamWords(day)}"
        }
        out = Regex("(?:₹|Rs\\.?\\s*)(\\d+(?:\\.\\d{1,2})?)", RegexOption.IGNORE_CASE).replace(out) { m ->
            val amt = Math.round(m.groupValues[1].toDoubleOrNull() ?: 0.0)
            "${numberToMalayalamWords(amt)} രൂപ"
        }
        out = Regex("(\\d+)\\s*°\\s*C\\b", RegexOption.IGNORE_CASE).replace(out) { m ->
            "${numberToMalayalamWords(m.groupValues[1].toLongOrNull() ?: 0L)} ഡിഗ്രി സെൽഷ്യസ്"
        }
        out = Regex("(\\d+)\\s*%").replace(out) { m ->
            "${numberToMalayalamWords(m.groupValues[1].toLongOrNull() ?: 0L)} ശതമാനം"
        }
        out = Regex("(\\d+)\\s*km/h\\b", RegexOption.IGNORE_CASE).replace(out) { m ->
            "മണിക്കൂറിൽ ${numberToMalayalamWords(m.groupValues[1].toLongOrNull() ?: 0L)} കിലോമീറ്റർ"
        }
        out = Regex("\\b(\\d{1,5})\\b").replace(out) { m ->
            val v = m.groupValues[1].toLongOrNull() ?: return@replace m.value
            if (v < 100000L) numberToMalayalamWords(v) else m.value
        }
        return out.replace(Regex("\\s{2,}"), " ").trim()
    }

    private fun transliterateLatinWordToMl(word: String): String {
        val w = word.lowercase(Locale.ROOT)
        var i = 0
        val sb = StringBuilder()
        while (i < w.length) {
            var matched = false
            for ((k, v) in LAT_CONSONANTS) {
                if (w.startsWith(k, i)) {
                    sb.append(v)
                    i += k.length
                    var vMatched = false
                    for ((vk, vv) in LAT_VOWELS_MATRA) {
                        if (w.startsWith(vk, i)) {
                            sb.append(vv)
                            i += vk.length
                            vMatched = true
                            break
                        }
                    }
                    if (!vMatched) sb.append('്')
                    matched = true
                    break
                }
            }
            if (matched) continue
            for ((vk, vv) in LAT_VOWELS_IND) {
                if (w.startsWith(vk, i)) {
                    sb.append(vv)
                    i += vk.length
                    matched = true
                    break
                }
            }
            if (!matched) {
                sb.append(w[i])
                i += 1
            }
        }
        return sb.toString()
    }

    fun manglishToMalayalam(text: String): String {
        var out = normalizeSpeechNumbersMl(text)
        for ((re, ml) in MANGLISH_WORD_TO_ML) {
            out = re.replace(out, ml)
        }
        val manglishPat = Regex("(aa|zh|nj|kk|tt|pp|uth|ith|ath|iyil|uyil)|(uka|anam|ikkam|ikku|unnu|illa|undu|aanu|ennu|athe|poyi|vannu|koode|kurich|atte|aayi|aano|alle|entha|engane|yum|nte|ine|inu|il)$", RegexOption.IGNORE_CASE)
        out = Regex("\\b[A-Za-z]{4,}\\b").replace(out) { m ->
            if (manglishPat.containsMatchIn(m.value)) transliterateLatinWordToMl(m.value) else m.value
        }
        return out.replace(Regex("\\s{2,}"), " ").trim()
    }

    /** Ensures Malayalam TTS receives proper Malayalam script + Malayalam number/date words (never raw Manglish). */
    fun toSpeechMalayalam(text: String): String {
        if (text.isBlank()) return text
        return if (hasMalayalamScript(text)) normalizeSpeechNumbersMl(text) else manglishToMalayalam(text)
    }

    private fun finalizeDualSpeech(display: String, rawSpeech: String): String {
        val needsMl = isMalayalamOrManglish(display) || isMalayalamOrManglish(rawSpeech)
        return if (rawSpeech.isNotEmpty()) {
            if (hasMalayalamScript(rawSpeech)) normalizeSpeechNumbersMl(rawSpeech)
            else if (needsMl) manglishToMalayalam(rawSpeech)
            else rawSpeech
        } else {
            if (needsMl) toSpeechMalayalam(display) else display
        }
    }

    /** Returns proper Malayalam script for screen/chat display (keeps English as-is). */
    fun toDisplayMalayalam(text: String): String {
        if (text.isBlank()) return text
        if (hasMalayalamScript(text)) return text
        return if (isMalayalamOrManglish(text)) manglishToMalayalam(text) else text
    }

    private fun resolveDisplayMalayalam(rawDisplay: String, rawSpeech: String): String {
        if (rawDisplay.isNotEmpty()) {
            if (hasMalayalamScript(rawDisplay)) return rawDisplay
            if (rawSpeech.isNotEmpty() && hasMalayalamScript(rawSpeech)) return rawSpeech
            return if (isMalayalamOrManglish(rawDisplay)) manglishToMalayalam(rawDisplay) else rawDisplay
        }
        return rawSpeech
    }

    fun parseDualReply(raw: String): DualReply {
        val trimmed = raw.trim()
        val unfenced = trimmed
            .replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*```$"), "")
            .trim()
        val start = unfenced.indexOf('{')
        val end = unfenced.lastIndexOf('}')
        if (start >= 0 && end > start) {
            try {
                val obj = JSONObject(unfenced.substring(start, end + 1))
                val rawDisplay = obj.optString("display", "").trim()
                val rawSpeech = obj.optString("speech", "").trim()
                if (rawDisplay.isNotEmpty() || rawSpeech.isNotEmpty()) {
                    val display = resolveDisplayMalayalam(rawDisplay, rawSpeech)
                    val speech = finalizeDualSpeech(display, rawSpeech)
                    return DualReply(display, speech, isJson = true)
                }
            } catch (_: Exception) {
                // Fall through to plain fallback.
            }
        }
        val display = toDisplayMalayalam(trimmed)
        val speech = if (isMalayalamOrManglish(trimmed)) toSpeechMalayalam(trimmed) else trimmed
        return DualReply(display, speech, isJson = false)
    }
}
