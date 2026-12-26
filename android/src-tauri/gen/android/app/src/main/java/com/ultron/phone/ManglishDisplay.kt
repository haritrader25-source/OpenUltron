package com.ultron.phone

/**
 * Deterministic Malayalam Unicode (U+0D00-U+0D7F) -> Latin Manglish transliterator.
 * Used when saving assistant text to LockedChatHistory / screen bubbles so Malayalam script
 * stays strictly inside TTS input and NEVER appears on screen.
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
    )

    fun hasMalayalamScript(text: String): Boolean = ML_SCRIPT_RE.containsMatchIn(text)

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
}
