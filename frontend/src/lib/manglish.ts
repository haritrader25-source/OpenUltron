/**
 * Bidirectional Manglish <-> Malayalam Unicode helper + Dual Reply ({ display, speech }) parser.
 *
 * Rules:
 * - Screen / chat bubbles: ALWAYS `display` (Latin Manglish, zero U+0D00-U+0D7F characters).
 * - TTS (primary voice & fallback): ALWAYS `speech` (proper Malayalam script with Malayalam
 *   number/date words). If `speech` is missing, transliterate `display` to Malayalam script
 *   before sending to TTS — never send raw Latin Manglish to Malayalam TTS.
 */

const ML_SCRIPT_RE = /[\u0D00-\u0D7F]/;

const VOWELS: Record<string, string> = {
  'അ': 'a', 'ആ': 'aa', 'ഇ': 'i', 'ഈ': 'ee', 'ഉ': 'u', 'ഊ': 'oo',
  'ഋ': 'ru', 'എ': 'e', 'ഏ': 'e', 'ഐ': 'ai', 'ഒ': 'o', 'ഓ': 'o', 'ഔ': 'au',
};

const MATRAS: Record<string, string> = {
  'ാ': 'aa', 'ി': 'i', 'ീ': 'ee', 'ു': 'u', 'ൂ': 'oo',
  'ൃ': 'ru', 'െ': 'e', 'േ': 'e', 'ൈ': 'ai', 'ൊ': 'o', 'ോ': 'o', 'ൗ': 'au', 'ൌ': 'au',
};

const CONSONANTS: Record<string, string> = {
  'ക': 'k', 'ഖ': 'kh', 'ഗ': 'g', 'ഘ': 'gh', 'ങ': 'ng',
  'ച': 'ch', 'ഛ': 'chh', 'ജ': 'j', 'ഝ': 'jh', 'ഞ': 'nj',
  'ട': 't', 'ഠ': 'th', 'ഡ': 'd', 'ഢ': 'dh', 'ണ': 'n',
  'ത': 'th', 'ഥ': 'th', 'ദ': 'd', 'ധ': 'dh', 'ന': 'n', 'ഩ': 'n',
  'പ': 'p', 'ഫ': 'ph', 'ബ': 'b', 'ഭ': 'bh', 'മ': 'm',
  'യ': 'y', 'ര': 'r', 'റ': 'r', 'ല': 'l', 'ള': 'l', 'ഴ': 'zh',
  'വ': 'v', 'ശ': 'sh', 'ഷ': 'sh', 'സ': 's', 'ഹ': 'h',
};

const CHILLU: Record<string, string> = {
  'ൺ': 'n', 'ൻ': 'n', 'ർ': 'r', 'ൽ': 'l', 'ൾ': 'l', 'ൿ': 'k',
};

const DIGITS: Record<string, string> = {
  '൦': '0', '൧': '1', '൨': '2', '൩': '3', '൪': '4',
  '൫': '5', '൬': '6', '൭': '7', '൮': '8', '൯': '9',
};

const VIRAMA = '്';

export function hasMalayalamScript(text: string): boolean {
  return ML_SCRIPT_RE.test(text);
}

/** Converts Malayalam Unicode text into readable Latin-letter Manglish (display only). */
export function malayalamToManglish(text: string): string {
  if (!hasMalayalamScript(text)) return text;
  const src = text
    .replace(/\u200c|\u200d/g, '')
    .replace(/സുപ്രഭാതം/g, 'Suprabhatham')
    .replace(/കൊച്ചി/g, 'Kochi')
    .replace(/കേരളം/g, 'Keralam')
    .replace(/കേരള/g, 'Kerala')
    .replace(/വാർത്തകൾ/g, 'varthakal')
    .replace(/വാർത്ത/g, 'vartha')
    .replace(/കാലാവസ്ഥ/g, 'kalavastha')
    .replace(/ട്രാഫിക്/g, 'traffic')
    .replace(/റിമൈൻഡറുകൾ/g, 'reminders')
    .replace(/റിമൈൻഡർ/g, 'reminder')
    .replace(/അലാം/g, 'alarm')
    .replace(/ഇന്ന്/g, 'innu')
    .replace(/നാളെ/g, 'naale')
    .replace(/ഇന്നത്തെ/g, 'innathe')
    .replace(/രാവിലെ/g, 'ravile')
    .replace(/വൈകുന്നേരം/g, 'vaikunneram')
    .replace(/രാത്രി/g, 'rathri')
    .replace(/മഴ/g, 'mazha')
    .replace(/ചിലവ്/g, 'chilavu')
    .replace(/രൂപ/g, 'roopa')
    .replace(/ശതമാനം/g, '%')
    .replace(/ഡിഗ്രി/g, 'degree')
    .replace(/സെൽഷ്യസ്/g, 'C')
    .replace(/ഹ്യുമിഡിറ്റി/g, 'humidity')
    .replace(/കിലോമീറ്റർ/g, 'km')
    .replace(/മണിക്കൂറിൽ/g, 'km/h')
    .replace(/ശരി,/g, 'Sheri,')
    .replace(/ശരി/g, 'sheri')
    .replace(/ഇപ്പോൾ/g, 'ippol')
    .replace(/കഴിഞ്ഞുപോയി/g, 'kazhinjupoyi')
    .replace(/മനസ്സിലായില്ല/g, 'manassilayilla')
    .replace(/ഓർമ്മിപ്പിക്കാൻ/g, 'ormippikkan')
    .replace(/ഓർമ്മിപ്പിക്കാം/g, 'ormippikkam')
    .replace(/എഴുന്നേൽക്കുക/g, 'ezhunelkkuka')
    .replace(/എഴുന്നേറ്റു/g, 'ezhunettu')
    .replace(/കഴിയുന്നില്ല/g, 'kazhiyunnilla')
    .replace(/കഴിഞ്ഞില്ല/g, 'kazhinjilla')
    .replace(/ലഭ്യമല്ല/g, 'labhyamalla')
    .replace(/ഒന്നുമില്ല/g, 'onnumilla')
    .replace(/ആണ്/g, 'aanu')
    .replace(/ആയി/g, 'aayi')
    .replace(/ഉണ്ട്/g, 'undu')
    .replace(/ഇല്ല/g, 'illa')
    .replace(/വേണം/g, 'venam')
    .replace(/വേണ്ട/g, 'venda')
    .replace(/മതി/g, 'mathi')
    .replace(/അതെ/g, 'athe')
    .replace(/ന്യൂസ്/g, 'News')
    .replace(/കിട്ടിയില്ല/g, 'kittiyilla')
    .replace(/വീണ്ടും/g, 'veendum')
    .replace(/നോക്കട്ടെ/g, 'nokkatte');

  let out = '';
  const chars = Array.from(src);
  for (let i = 0; i < chars.length; i++) {
    const ch = chars[i];
    const next = chars[i + 1] ?? '';

    if (VOWELS[ch]) {
      out += VOWELS[ch];
    } else if (CONSONANTS[ch]) {
      const base = CONSONANTS[ch];
      if (next === VIRAMA) {
        out += base;
        i += 1;
      } else if (MATRAS[next]) {
        out += base + MATRAS[next];
        i += 1;
      } else {
        const isWordEnd = !next || /[\s.,!?;:()\-/"']/.test(next);
        out += isWordEnd ? base : base + 'a';
      }
    } else if (CHILLU[ch]) {
      out += CHILLU[ch];
    } else if (ch === 'ം') {
      out += 'm';
    } else if (ch === 'ഃ') {
      out += 'h';
    } else if (ch === VIRAMA) {
      // Skip stray virama.
    } else if (MATRAS[ch]) {
      out += MATRAS[ch];
    } else if (DIGITS[ch]) {
      out += DIGITS[ch];
    } else if (!ML_SCRIPT_RE.test(ch)) {
      out += ch;
    }
  }
  return out
    .replace(/([a-z])([A-Z])/g, '$1 $2')
    .replace(/\s+([.,!?;:])/g, '$1')
    .replace(/\s{2,}/g, ' ')
    .trim();
}

/** Guarantees screen/chat bubble text is always Latin Manglish (never Malayalam Unicode script). */
export function toDisplayManglish(text: string): string {
  return hasMalayalamScript(text) ? malayalamToManglish(text) : text;
}

// ---------------------------------------------------------------------------
// Malayalam number / date words & Manglish -> Malayalam script (TTS ONLY)
// ---------------------------------------------------------------------------

const ML_UNITS = [
  'പൂജ്യം', 'ഒന്ന്', 'രണ്ട്', 'മൂന്ന്', 'നാല്', 'അഞ്ച്', 'ആറ്', 'ഏഴ്', 'എട്ട്', 'ഒൻപത്',
  'പത്ത്', 'പതിനൊന്ന്', 'പന്ത്രണ്ട്', 'പതിമൂന്ന്', 'പതിനാല്', 'പതിനഞ്ച്', 'പതിനാറ്', 'പതിനേഴ്', 'പതിനെട്ട്', 'പത്തൊൻപത്',
];
const ML_TENS = ['', '', 'ഇരുപത്', 'മുപ്പത്', 'നാൽപ്പത്', 'അൻപത്', 'അറുപത്', 'എഴുപത്', 'എൺപത്', 'തൊണ്ണൂറ്'];
const ML_TENS_JOIN = ['', '', 'ഇരുപത്തി', 'മുപ്പത്തി', 'നാൽപ്പത്തി', 'അൻപത്തി', 'അറുപത്തി', 'എഴുപത്തി', 'എൺപത്തി', 'തൊണ്ണൂറ്റി'];
const ML_HUNDREDS = ['', 'നൂറ്', 'ഇരുന്നൂറ്', 'മുന്നൂറ്', 'നാനൂറ്', 'അഞ്ഞൂറ്', 'അറുനൂറ്', 'എഴുനൂറ്', 'എണ്ണൂറ്', 'തൊള്ളായിരം'];
const ML_HUNDREDS_JOIN = ['', 'നൂറ്റി', 'ഇരുന്നൂറ്റി', 'മുന്നൂറ്റി', 'നാനൂറ്റി', 'അഞ്ഞൂറ്റി', 'അറുനൂറ്റി', 'എഴുനൂറ്റി', 'എണ്ണൂറ്റി', 'തൊള്ളായിരത്തി'];

const MONTHS_ML: Record<string, string> = {
  jan: 'ജനുവരി', january: 'ജനുവരി',
  feb: 'ഫെബ്രുവരി', february: 'ഫെബ്രുവരി',
  mar: 'മാർച്ച്', march: 'മാർച്ച്',
  apr: 'ഏപ്രിൽ', april: 'ഏപ്രിൽ',
  may: 'മേയ്',
  jun: 'ജൂൺ', june: 'ജൂൺ',
  jul: 'ജൂലൈ', july: 'ജൂലൈ',
  aug: 'ഓഗസ്റ്റ്', august: 'ഓഗസ്റ്റ്',
  sep: 'സെപ്റ്റംബർ', sept: 'സെപ്റ്റംബർ', september: 'സെപ്റ്റംബർ',
  oct: 'ഒക്ടോബർ', october: 'ഒക്ടോബർ',
  nov: 'നവംബർ', november: 'നവംബർ',
  dec: 'ഡിസംബർ', december: 'ഡിസംബർ',
};

export function numberToMalayalamWords(n: number): string {
  const v = Math.floor(Math.abs(n));
  if (!Number.isFinite(v)) return String(n);
  if (v < 20) return ML_UNITS[v];
  if (v < 100) {
    const t = Math.floor(v / 10);
    const r = v % 10;
    return r === 0 ? ML_TENS[t] : `${ML_TENS_JOIN[t]}${ML_UNITS[r]}`;
  }
  if (v < 1000) {
    const h = Math.floor(v / 100);
    const r = v % 100;
    return r === 0 ? ML_HUNDREDS[h] : `${ML_HUNDREDS_JOIN[h]} ${numberToMalayalamWords(r)}`;
  }
  if (v < 100000) {
    const th = Math.floor(v / 1000);
    const r = v % 1000;
    const head = th === 1 ? (r === 0 ? 'ആയിരം' : 'ആയിരത്തി') : `${numberToMalayalamWords(th)} ${r === 0 ? 'ആയിരം' : 'ആയിരത്തി'}`;
    return r === 0 ? head : `${head} ${numberToMalayalamWords(r)}`;
  }
  return String(v);
}

/** Converts times, dates, currency, temps, percentages, and numbers to Malayalam words for clean TTS. */
export function normalizeSpeechNumbersMl(text: string): string {
  return text
    // Times: 4:17 PM / 7:00 AM
    .replace(/\b(\d{1,2}):(\d{2})\s*(am|pm|a\.m\.|p\.m\.)?\b/gi, (_, hStr: string, mStr: string, ap?: string) => {
      const h = Number(hStr);
      const m = Number(mStr);
      if (h > 23 || m > 59) return `${hStr}:${mStr}`;
      const period = ap
        ? ap.toLowerCase().startsWith('a')
          ? 'രാവിലെ '
          : h >= 7 && h < 12
            ? 'രാത്രി '
            : 'വൈകുന്നേരം '
        : '';
      const h12 = h % 12 === 0 ? 12 : h % 12;
      const minPart = m === 0 ? 'മണി' : m === 30 ? 'അര' : numberToMalayalamWords(m);
      return `${period}${numberToMalayalamWords(h12)} ${minPart}`;
    })
    // Dates: "26 Dec" or "Dec 26"
    .replace(/\b(\d{1,2})\s+(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t|tember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\b/gi, (_, d: string, mon: string) => {
      const mlMon = MONTHS_ML[mon.toLowerCase()];
      return mlMon ? `${mlMon} ${numberToMalayalamWords(Number(d))}` : _;
    })
    .replace(/\b(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t|tember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\s+(\d{1,2})\b/gi, (_, mon: string, d: string) => {
      const mlMon = MONTHS_ML[mon.toLowerCase()];
      return mlMon ? `${mlMon} ${numberToMalayalamWords(Number(d))}` : _;
    })
    // Currency: ₹300 / Rs. 300
    .replace(/(?:₹|Rs\.?\s*)(\d+(?:\.\d{1,2})?)/gi, (_, amt: string) => `${numberToMalayalamWords(Math.round(Number(amt)))} രൂപ`)
    // Temperature: 28°C / 28 °C
    .replace(/(\d+)\s*°\s*C\b/gi, (_, t: string) => `${numberToMalayalamWords(Number(t))} ഡിഗ്രി സെൽഷ്യസ്`)
    // Percentage: 85%
    .replace(/(\d+)\s*%/g, (_, p: string) => `${numberToMalayalamWords(Number(p))} ശതമാനം`)
    // Wind speed: 12 km/h
    .replace(/(\d+)\s*km\/h\b/gi, (_, k: string) => `മണിക്കൂറിൽ ${numberToMalayalamWords(Number(k))} കിലോമീറ്റർ`)
    // Standalone integers (up to 5 digits)
    .replace(/\b(\d{1,5})\b/g, (whole, num: string) => {
      const v = Number(num);
      return Number.isFinite(v) && v < 100000 ? numberToMalayalamWords(v) : whole;
    })
    .replace(/\s{2,}/g, ' ')
    .trim();
}

const MANGLISH_WORD_TO_ML: Array<[RegExp, string]> = [
  [/\bnews\s+kittiyilla,\s*veendum\s+nokkatte\??/gi, 'ന്യൂസ് കിട്ടിയില്ല, വീണ്ടും നോക്കട്ടെ?'],
  [/\bsuprabhatham\b/gi, 'സുപ്രഭാതം'],
  [/\bgood\s+morning\b/gi, 'ഗുഡ് മോർണിംഗ്'],
  [/\bkochi\b/gi, 'കൊച്ചി'],
  [/\bkeralam\b/gi, 'കേരളം'],
  [/\bkerala\b/gi, 'കേരള'],
  [/\bernakulam\b/gi, 'എറണാകുളം'],
  [/\bvarthakal\b/gi, 'വാർത്തകൾ'],
  [/\bvartha\b/gi, 'വാർത്ത'],
  [/\bkalavastha\b/gi, 'കാലാവസ്ഥ'],
  [/\btraffic\b/gi, 'ട്രാഫിക്'],
  [/\bupdates?\b/gi, 'അപ്ഡേറ്റ്'],
  [/\bheadlines?\b/gi, 'വാർത്തകൾ'],
  [/\bnews\b/gi, 'ന്യൂസ്'],
  [/\bweather\b/gi, 'കാലാവസ്ഥ'],
  [/\bhumidity\b/gi, 'ഹ്യുമിഡിറ്റി'],
  [/\btemperature\b/gi, 'താപനില'],
  [/\brain\b|\bmazha\b/gi, 'മഴ'],
  [/\breminders?\b/gi, 'റിമൈൻഡർ'],
  [/\balarm\b/gi, 'അലാം'],
  [/\bwake-?up\b/gi, 'വേക്കപ്പ്'],
  [/\binnathe\b/gi, 'ഇന്നത്തെ'],
  [/\binnu\b/gi, 'ഇന്ന്'],
  [/\bnaale\b/gi, 'നാളെ'],
  [/\bippol\b|\bippo\b/gi, 'ഇപ്പോൾ'],
  [/\bravile\b/gi, 'രാവിലെ'],
  [/\bvaikunneram\b|\bvaikittu\b/gi, 'വൈകുന്നേരം'],
  [/\brathri\b/gi, 'രാത്രി'],
  [/\buchakku\b/gi, 'ഉച്ചയ്ക്ക്'],
  [/\bithaanu\b/gi, 'ഇതാണ്'],
  [/\bithu\b/gi, 'ഇത്'],
  [/\bathu\b/gi, 'അത്'],
  [/\baan[eu]\b|\baanu\b/gi, 'ആണ്'],
  [/\baayi\b/gi, 'ആയി'],
  [/\baano\b/gi, 'ആണോ'],
  [/\balle\b/gi, 'അല്ലേ'],
  [/\bennu\b/gi, 'എന്ന്'],
  [/\bentha\b/gi, 'എന്താ'],
  [/\benthokke\b/gi, 'എന്തൊക്കെ'],
  [/\bengane\b/gi, 'എങ്ങനെ'],
  [/\bethra\b/gi, 'എത്ര'],
  [/\bkittiyilla\b/gi, 'കിട്ടിയില്ല'],
  [/\bveendum\b/gi, 'വീണ്ടും'],
  [/\bnokkatte\b/gi, 'നോക്കട്ടെ'],
  [/\bcheythu\b/gi, 'ചെയ്തു'],
  [/\bcheyyu\b|\bchey\b/gi, 'ചെയ്യൂ'],
  [/\bcheyyam\b/gi, 'ചെയ്യാം'],
  [/\bcheyyano\b/gi, 'ചെയ്യണോ'],
  [/\bparayu\b|\bpara\b/gi, 'പറയൂ'],
  [/\bparayam\b/gi, 'പറയാം'],
  [/\bnjan\b/gi, 'ഞാൻ'],
  [/\bnee\b/gi, 'നീ'],
  [/\bente\b/gi, 'എന്റെ'],
  [/\bninte\b/gi, 'നിന്റെ'],
  [/\bundu?\b/gi, 'ഉണ്ട്'],
  [/\billa\b/gi, 'ഇല്ല'],
  [/\bvenam\b/gi, 'വേണം'],
  [/\bvenda\b/gi, 'വേണ്ട'],
  [/\bsheri\b|\bseri\b/gi, 'ശരി'],
  [/\bmathi\b/gi, 'മതി'],
  [/\bathe\b/gi, 'അതെ'],
  [/\bchilavu?\b|\bchelavu?\b/gi, 'ചിലവ്'],
  [/\broopa\b|\brupees?\b/gi, 'രൂപ'],
  [/\bezhunettu\b/gi, 'എഴുന്നേറ്റു'],
  [/\bormippikkan\b/gi, 'ഓർമ്മിപ്പിക്കാൻ'],
  [/\bormippikkam\b/gi, 'ഓർമ്മിപ്പിക്കാം'],
  [/\bkooduthal\b|\bkoode\b/gi, 'കൂടുതൽ'],
  [/\bkurichu\b|\bkurich\b/gi, 'കുറിച്ച്'],
  [/\bmanassilayilla\b/gi, 'മനസ്സിലായില്ല'],
  [/\bkazhinjupoyi\b/gi, 'കഴിഞ്ഞുപോയി'],
  [/\bkazhinju\b|\bkazhinj\b/gi, 'കഴിഞ്ഞ്'],
  [/\bset\s+cheythu\b/gi, 'സെറ്റ് ചെയ്തു'],
  [/\bplay\s+cheyyunnu\b/gi, 'പ്ലേ ചെയ്യുന്നു'],
  [/\bvannu\b/gi, 'വന്നു'],
  [/\bpoyi\b/gi, 'പോയി'],
  [/\bolam\b/gi, 'ഓളം'],
  [/\bmaasam\b/gi, 'മാസം'],
  [/\bee\b/gi, 'ഈ'],
  [/\bozhinju\b/gi, 'ഒഴിഞ്ഞ്'],
  [/\bulla\b/gi, 'ഉള്ള'],
  [/\bputhiya\b/gi, 'പുതിയ'],
  [/\bchaya\b/gi, 'ചായ'],
  [/\bpetrol\w*/gi, 'പെട്രോൾ'],
  [/\bfood\b/gi, 'ഭക്ഷണം'],
  [/\btravel\b/gi, 'യാത്ര'],
  [/\bbills?\b/gi, 'ബിൽ'],
  [/\bshopping\b/gi, 'ഷോപ്പിംഗ്'],
  [/\bother\b/gi, 'മറ്റുള്ളവ'],
  [/\bstop\b/gi, 'സ്റ്റോപ്പ്'],
  [/\bsnooze\b/gi, 'സ്നൂസ്'],
  [/\bsaved\s+expense\b/gi, 'സേവ് ചെയ്ത ചിലവ്'],
  [/\bsave\s+cheythu\b/gi, 'സേവ് ചെയ്തു'],
];

const MANGLISH_HINT_RE =
  /\b(aanu|aane|aano|alle|ennu|cheyyu|cheythu|cheyyam|cheyyano|chey|njan|nee|ente|ninte|entha|enthu|enthokke|engane|ethra|illa|undu|und|venam|venda|parayu|parayam|para|kittiyilla|veendum|nokkatte|vartha|varthakal|innathe|puthiya|aayi|mazha|kochi|ernakulam|kerala|keralam|naale|innu|ippo|ippol|ravile|uchakku|vaikunneram|vaikittu|rathri|poyi|vannu|koode|kooduthal|kurichu|kurich|sheri|seri|mathi|athe|ezhunettu|ezhunelkkuka|kalavastha|chilavu|chelavu|roopa|maasam|ormichu|ormippikkan|ormippikkam|kazhinju|kazhinjupoyi|manassilayilla|labhyamalla|onnumilla|suprabhatham|ithaanu|ithu|athu|nirthu|chaya)\b/i;

/** Returns true if text contains Malayalam script or distinctive Manglish words. */
export function isMalayalamOrManglish(text: string): boolean {
  return hasMalayalamScript(text) || MANGLISH_HINT_RE.test(text);
}

const LAT_CONSONANTS: Array<[string, string]> = [
  ['chh', 'ഛ'], ['ch', 'ച'], ['kh', 'ഖ'], ['gh', 'ഘ'], ['ng', 'ങ'], ['nj', 'ഞ'],
  ['jh', 'ഝ'], ['th', 'ത'], ['dh', 'ധ'], ['ph', 'ഫ'], ['bh', 'ഭ'], ['sh', 'ശ'], ['zh', 'ഴ'],
  ['k', 'ക'], ['g', 'ഗ'], ['j', 'ജ'], ['t', 'ട'], ['d', 'ഡ'], ['n', 'ന'],
  ['p', 'പ'], ['b', 'ബ'], ['m', 'മ'], ['y', 'യ'], ['r', 'ര'], ['l', 'ല'],
  ['v', 'വ'], ['w', 'വ'], ['s', 'സ'], ['h', 'ഹ'], ['f', 'ഫ'], ['z', 'സ'],
];

const LAT_VOWELS_IND: Array<[string, string]> = [
  ['aa', 'ആ'], ['ee', 'ഈ'], ['oo', 'ഊ'], ['ai', 'ഐ'], ['au', 'ഔ'],
  ['a', 'അ'], ['i', 'ഇ'], ['u', 'ഉ'], ['e', 'എ'], ['o', 'ഒ'],
];

const LAT_VOWELS_MATRA: Array<[string, string]> = [
  ['aa', 'ാ'], ['ee', 'ീ'], ['oo', 'ൂ'], ['ai', 'ൈ'], ['au', 'ൗ'],
  ['a', ''], ['i', 'ി'], ['u', 'ു'], ['e', 'െ'], ['o', 'ൊ'],
];

function transliterateLatinWordToMl(word: string): string {
  if (!/^[A-Za-z]+$/.test(word) || word.length <= 2) return word;
  const w = word.toLowerCase();
  let i = 0;
  let out = '';
  while (i < w.length) {
    let matched = false;
    for (const [k, v] of LAT_CONSONANTS) {
      if (w.startsWith(k, i)) {
        out += v;
        i += k.length;
        let vMatched = false;
        for (const [vk, vv] of LAT_VOWELS_MATRA) {
          if (w.startsWith(vk, i)) {
            out += vv;
            i += vk.length;
            vMatched = true;
            break;
          }
        }
        if (!vMatched) {
          out += '്';
        }
        matched = true;
        break;
      }
    }
    if (matched) continue;
    for (const [vk, vv] of LAT_VOWELS_IND) {
      if (w.startsWith(vk, i)) {
        out += vv;
        i += vk.length;
        matched = true;
        break;
      }
    }
    if (!matched) {
      out += w[i];
      i += 1;
    }
  }
  return out;
}

/** Transliterates Latin Manglish text to Malayalam script so TTS never reads raw Manglish. */
export function manglishToMalayalam(text: string): string {
  let out = normalizeSpeechNumbersMl(text);
  for (const [re, ml] of MANGLISH_WORD_TO_ML) {
    out = out.replace(re, ml);
  }
  // Only transliterate words with distinctive Manglish phonetics/suffixes so English loanwords stay readable.
  out = out.replace(/\b[A-Za-z]{4,}\b/g, (word) => {
    const lw = word.toLowerCase();
    const looksManglish =
      /(aa|zh|nj|kk|tt|pp|uth|ith|ath|iyil|uyil)/.test(lw) ||
      /(uka|anam|ikkam|ikku|unnu|illa|undu|aanu|ennu|athe|poyi|vannu|koode|kurich|atte|aayi|aano|alle|entha|engane|yum|nte|ine|inu|il)$/.test(lw);
    return looksManglish ? transliterateLatinWordToMl(word) : word;
  });
  return out.replace(/\s{2,}/g, ' ').trim();
}

/** Prepares text specifically for Malayalam TTS: proper Malayalam script + Malayalam number/date words. */
export function toSpeechMalayalam(text: string): string {
  if (!text.trim()) return text;
  if (hasMalayalamScript(text)) {
    return normalizeSpeechNumbersMl(text);
  }
  return manglishToMalayalam(text);
}

export type DualReply = {
  display: string;
  speech: string;
  isJson: boolean;
};

function unescapeJsonFragment(s: string): string {
  return s
    .replace(/\\"/g, '"')
    .replace(/\\n/g, ' ')
    .replace(/\\r/g, ' ')
    .replace(/\\t/g, ' ')
    .replace(/\\\\/g, '\\');
}

/** Extracts the partial "display" field while Gemini is streaming JSON so raw braces never flash on screen. */
export function extractPartialDisplay(raw: string): string {
  const cleaned = raw.trimStart().replace(/^```(?:json)?\s*/i, '');
  const m = cleaned.match(/"display"\s*:\s*"((?:\\.|[^"\\])*)/);
  if (m) return unescapeJsonFragment(m[1]);
  return '';
}

function finalizeDualSpeech(display: string, rawSpeech: string): string {
  const needsMl = isMalayalamOrManglish(display) || isMalayalamOrManglish(rawSpeech);
  if (rawSpeech) {
    if (hasMalayalamScript(rawSpeech)) return normalizeSpeechNumbersMl(rawSpeech);
    return needsMl ? manglishToMalayalam(rawSpeech) : rawSpeech;
  }
  return needsMl ? toSpeechMalayalam(display) : display;
}

/** Returns proper Malayalam script for screen/chat display (keeps English as-is). */
export function toDisplayMalayalam(text: string): string {
  if (!text.trim()) return text;
  if (hasMalayalamScript(text)) return text;
  return isMalayalamOrManglish(text) ? manglishToMalayalam(text) : text;
}

function resolveDisplayMalayalam(rawDisplay: string, rawSpeech: string): string {
  if (rawDisplay) {
    if (hasMalayalamScript(rawDisplay)) return rawDisplay;
    if (rawSpeech && hasMalayalamScript(rawSpeech)) return rawSpeech;
    return isMalayalamOrManglish(rawDisplay) ? manglishToMalayalam(rawDisplay) : rawDisplay;
  }
  return rawSpeech;
}

/** Parses Gemini's {"display":"...","speech":"..."} reply: Malayalam script for BOTH display and speech. TTS logic unchanged. */
export function parseDualReply(raw: string): DualReply {
  const trimmed = raw.trim();
  const unfenced = trimmed.replace(/^```(?:json)?\s*/i, '').replace(/\s*```$/i, '').trim();
  const jsonStart = unfenced.indexOf('{');
  const jsonEnd = unfenced.lastIndexOf('}');

  if (jsonStart >= 0 && jsonEnd > jsonStart) {
    try {
      const parsed = JSON.parse(unfenced.slice(jsonStart, jsonEnd + 1)) as { display?: unknown; speech?: unknown };
      if (parsed && typeof parsed === 'object' && (typeof parsed.display === 'string' || typeof parsed.speech === 'string')) {
        const rawDisplay = typeof parsed.display === 'string' ? parsed.display.trim() : '';
        const rawSpeech = typeof parsed.speech === 'string' ? parsed.speech.trim() : '';
        const display = resolveDisplayMalayalam(rawDisplay, rawSpeech);
        const speech = finalizeDualSpeech(display, rawSpeech);
        return { display, speech, isJson: true };
      }
    } catch {
      // Fall through to regex extraction for slightly truncated JSON.
      const dm = unfenced.match(/"display"\s*:\s*"((?:\\.|[^"\\])*)"/);
      const sm = unfenced.match(/"speech"\s*:\s*"((?:\\.|[^"\\])*)"/);
      if (dm || sm) {
        const rawDisplay = dm ? unescapeJsonFragment(dm[1]).trim() : '';
        const rawSpeech = sm ? unescapeJsonFragment(sm[1]).trim() : '';
        const display = resolveDisplayMalayalam(rawDisplay, rawSpeech);
        const speech = finalizeDualSpeech(display, rawSpeech);
        return { display, speech, isJson: true };
      }
    }
  }

  const display = toDisplayMalayalam(trimmed);
  const speech = isMalayalamOrManglish(trimmed) ? toSpeechMalayalam(trimmed) : trimmed;
  return { display, speech, isJson: false };
}
